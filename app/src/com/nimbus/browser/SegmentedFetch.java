package com.nimbus.browser;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 3.9.0: многопоточная загрузка по HTTP Range (принцип Prism Download Manager).
 *
 *  - до N параллельных соединений на файл (по умолчанию 8, максимум 16);
 *  - динамическое дробление: освободившееся соединение забирает половину
 *    самого большого оставшегося куска, поэтому хвост не ждёт одного медленного сокета;
 *  - запись прямо в итоговый файл (файл заранее выделяется нужного размера);
 *  - докачка: состояние по частям сохраняется на диск ПОСЛЕ fsync данных,
 *    при возобновлении проверяются размер, ETag и Last-Modified;
 *  - сервер, который режет соединения (429/503), получает меньше параллельных потоков;
 *  - сбой соединения: переподключение с места обрыва, до 6 попыток на кусок.
 *
 * Класс не зависит от Android: тестируется на обычной JVM (см. /tmp/p/tests/v390).
 */
public final class SegmentedFetch {

    public static final int DEFAULT_CONNECTIONS = 8;
    public static final int MAX_CONNECTIONS = 16;
    /** Меньше этого размера — обычная одиночная загрузка. */
    public static final long MIN_TOTAL = 2L << 20;
    static final long MIN_PART = 256L << 10;     // начальный кусок не меньше 256 КБ
    static final long MIN_SPLIT = 512L << 10;    // дробим только остаток от 1 МБ
    static final int CHUNK = 64 << 10;           // 64 КБ на одну операцию чтения/записи
    static final int MAX_ATTEMPTS = 6;           // попыток подряд на один поток

    public interface Control { boolean stopRequested(); }
    public interface Progress { void onBytes(long received); }

    /** Что проверяем при докачке: если хоть что-то изменилось — качаем заново. */
    public static final class Meta {
        public final long total;
        public final String etag;
        public final String lastModified;

        public Meta(long total, String etag, String lastModified) {
            this.total = total;
            this.etag = etag;
            this.lastModified = lastModified;
        }

        public boolean sameAs(Meta o) {
            return o != null && total == o.total && eq(etag, o.etag) && eq(lastModified, o.lastModified);
        }

        private static boolean eq(String a, String b) { return a == null ? b == null : a.equals(b); }
    }

    /** Файл на сервере изменился (ETag / размер / 200 вместо 206). Качать заново. */
    public static final class ChangedException extends IOException {
        private static final long serialVersionUID = 1L;
        public ChangedException(String m) { super(m); }
    }

    /** Сервер не отдаёт диапазоны. Нужна одиночная загрузка. */
    public static final class NoRangeException extends IOException {
        private static final long serialVersionUID = 1L;
        public NoRangeException(String m) { super(m); }
    }

    static final class ServerLimitException extends IOException {
        private static final long serialVersionUID = 1L;
        ServerLimitException(String m) { super(m); }
    }

    /** Сохранённое состояние для докачки. */
    public static final class State {
        public String url;
        public Meta meta;
        public List<long[]> segs = new ArrayList<>();   // {start, end, written}
    }

    // ------------------------------------------------------------------
    // Пробный запрос: есть ли Range и каков размер ресурса
    // ------------------------------------------------------------------

    /** Вернёт метаданные, если сервер отвечает 206 на Range. Иначе null. */
    public static Meta probe(String url, Map<String, String> headers) throws IOException {
        HttpURLConnection c = open(url, headers, "bytes=0-0", null);
        try {
            int code = c.getResponseCode();
            if (code != 206) return null;
            long total = parseTotal(c.getHeaderField("Content-Range"));
            if (total <= 0) return null;
            return new Meta(total, c.getHeaderField("ETag"), c.getHeaderField("Last-Modified"));
        } finally {
            c.disconnect();
        }
    }

    // ------------------------------------------------------------------
    // Состояние на диске
    // ------------------------------------------------------------------

    public static void saveState(File f, String url, Meta m, List<long[]> segs) throws IOException {
        if (url.indexOf('\n') >= 0 || url.indexOf('\r') >= 0) throw new IOException("ссылка с переводом строки");
        StringBuilder sb = new StringBuilder("NSEG1\n");
        sb.append("url=").append(url).append('\n');
        sb.append("total=").append(m.total).append('\n');
        if (m.etag != null) sb.append("etag=").append(m.etag).append('\n');
        if (m.lastModified != null) sb.append("lm=").append(m.lastModified).append('\n');
        for (long[] s : segs) {
            sb.append("seg=").append(s[0]).append(',').append(s[1]).append(',').append(s[2]).append('\n');
        }
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) {
            o.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            o.getFD().sync();
        }
        if (!tmp.renameTo(f)) {
            f.delete();
            if (!tmp.renameTo(f)) throw new IOException("состояние загрузки не записалось");
        }
    }

    /** Читает состояние. Битый или неполный файл — null (качаем заново). */
    public static State loadState(File f) {
        if (f == null || !f.isFile()) return null;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new java.io.FileInputStream(f), StandardCharsets.UTF_8))) {
            String first = r.readLine();
            if (!"NSEG1".equals(first)) return null;
            State st = new State();
            String url = null, etag = null, lm = null;
            long total = -1;
            String line;
            while ((line = r.readLine()) != null) {
                int eq = line.indexOf('=');
                if (eq < 0) continue;
                String k = line.substring(0, eq);
                String v = line.substring(eq + 1);
                if ("url".equals(k)) url = v;
                else if ("total".equals(k)) total = Long.parseLong(v);
                else if ("etag".equals(k)) etag = v;
                else if ("lm".equals(k)) lm = v;
                else if ("seg".equals(k)) {
                    String[] p = v.split(",");
                    st.segs.add(new long[]{Long.parseLong(p[0]), Long.parseLong(p[1]), Long.parseLong(p[2])});
                }
            }
            if (url == null || total <= 0 || st.segs.isEmpty()) return null;
            for (long[] s : st.segs) {
                if (s[0] < 0 || s[2] < s[0] || s[1] > total || s[2] > s[1]) return null;
            }
            st.url = url;
            st.meta = new Meta(total, etag, lm);
            return st;
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Загрузка
    // ------------------------------------------------------------------

    /**
     * Качает файл в {@code out}. Возвращает true, если файл полностью докачан,
     * false, если остановлено по {@code ctl} (состояние сохранено для докачки).
     * {@code resume} — сохранённые части из {@link #loadState}, или null для новой загрузки.
     */
    public static boolean download(String url, Map<String, String> headers, Meta meta, File out, File stateFile,
                                   List<long[]> resume, int conns, Control ctl, Progress prog) throws IOException {
        if (conns < 1) conns = 1;
        if (conns > MAX_CONNECTIONS) conns = MAX_CONNECTIONS;
        List<long[]> init;
        if (resume == null) {
            init = split(meta.total, conns);
        } else {
            init = new ArrayList<>(resume);
            fillTo(init, conns);
        }
        RandomAccessFile raf = new RandomAccessFile(out, "rw");
        try {
            if (raf.length() != meta.total) raf.setLength(meta.total);
            Engine e = new Engine(url, headers, meta, raf.getChannel(), init, conns, ctl, prog);
            return e.run(stateFile);
        } finally {
            raf.close();
        }
    }

    static List<long[]> split(long total, int conns) {
        int k = (int) Math.max(1, Math.min(conns, total / MIN_PART));
        List<long[]> r = new ArrayList<>();
        for (int i = 0; i < k; i++) {
            long s = total * i / k;
            long e = total * (i + 1) / k;
            r.add(new long[]{s, e, s});
        }
        return r;
    }

    /** При докачке дробим самые длинные остатки, пока соединений меньше, чем нужно. */
    static void fillTo(List<long[]> segs, int conns) {
        while (segs.size() < conns) {
            int best = -1;
            long bestRem = 0;
            for (int i = 0; i < segs.size(); i++) {
                long[] s = segs.get(i);
                long rem = s[1] - s[2];
                if (rem > bestRem) { bestRem = rem; best = i; }
            }
            if (best < 0 || bestRem < 2 * MIN_SPLIT) break;
            long[] s = segs.get(best);
            long mid = s[2] + (s[1] - s[2]) / 2;
            segs.add(new long[]{mid, s[1], mid});
            s[1] = mid;
        }
    }

    // ------------------------------------------------------------------
    // HTTP
    // ------------------------------------------------------------------

    private static HttpURLConnection open(String url, Map<String, String> headers, String range, String ifRange)
            throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
        }
        // сжатие ломает смещения в Content-Range: для кусков просим сырые байты
        c.setRequestProperty("Accept-Encoding", "identity");
        c.setRequestProperty("Range", range);
        if (ifRange != null) c.setRequestProperty("If-Range", ifRange);
        return c;
    }

    /** "bytes 100-199/1000" → 1000; "*" или мусор → -1. */
    static long parseTotal(String cr) {
        if (cr == null) return -1;
        int slash = cr.lastIndexOf('/');
        if (slash < 0) return -1;
        try { return Long.parseLong(cr.substring(slash + 1).trim()); }
        catch (NumberFormatException e) { return -1; }
    }

    /** "bytes 100-199/1000" → 100. */
    static long parseStart(String cr) {
        if (cr == null) return -1;
        int sp = cr.indexOf(' ');
        int dash = cr.indexOf('-');
        if (sp < 0 || dash < 0 || dash < sp) return -1;
        try { return Long.parseLong(cr.substring(sp + 1, dash).trim()); }
        catch (NumberFormatException e) { return -1; }
    }

    // ------------------------------------------------------------------
    // Движок
    // ------------------------------------------------------------------

    /** Кусок файла: [start, end). written — записано подряд от start. pos — зарезервировано. */
    static final class Seg {
        final long start;
        long end;
        long pos;
        long written;
        int owner = -1;

        Seg(long start, long end, long written) {
            this.start = start;
            this.end = end;
            this.pos = written;
            this.written = written;
        }
    }

    private static final class Engine {
        final String url;
        final Map<String, String> headers;
        final Meta meta;
        final FileChannel ch;
        final Control ctl;
        final Progress prog;
        final int conns;
        final List<Seg> segs = new ArrayList<>();      // доступ только под synchronized(this)
        final AtomicInteger limit;
        final AtomicLong received = new AtomicLong();
        final AtomicReference<Throwable> fatal = new AtomicReference<>();
        volatile Throwable lastErr;

        Engine(String url, Map<String, String> headers, Meta meta, FileChannel ch, List<long[]> init,
               int conns, Control ctl, Progress prog) {
            this.url = url;
            this.headers = headers;
            this.meta = meta;
            this.ch = ch;
            this.ctl = ctl;
            this.prog = prog;
            this.conns = conns;
            this.limit = new AtomicInteger(conns);
            for (long[] s : init) segs.add(new Seg(s[0], s[1], s[2]));
        }

        boolean run(File stateFile) throws IOException {
            long done = 0;
            for (Seg s : segs) done += s.written - s.start;
            received.set(done);

            Thread[] ts = new Thread[conns];
            for (int i = 0; i < conns; i++) {
                final int id = i;
                ts[i] = new Thread(() -> work(id), "seg-dl-" + i);
                ts[i].setDaemon(true);
            }
            for (Thread t : ts) t.start();

            long savedAt = -1;
            while (true) {
                boolean any = false;
                for (Thread t : ts) {
                    try {
                        t.join(400);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException("прервано");
                    }
                    if (t.isAlive()) any = true;
                }
                long r = received.get();
                if (r != savedAt) {
                    savedAt = r;
                    saveState(stateFile);
                }
                if (!any) break;
            }

            Throwable f = fatal.get();
            if (f instanceof IOException) throw (IOException) f;
            if (f != null) throw new IOException(f);

            if (allDone()) {
                ch.force(true);
                // Части могли скачаться из разных версий файла (часть соединений уже шла
                // по старым байтам). Повторный probe ловит это по ETag / размеру / дате.
                try {
                    Meta now = probe(url, headers);
                    if (now != null && !now.sameAs(meta)) {
                        throw new ChangedException("файл изменился во время загрузки");
                    }
                } catch (ChangedException e) {
                    throw e;
                } catch (IOException ignored) {
                    // сети нет на контрольном запросе: данные полные, принимаем
                }
                stateFile.delete();
                new File(stateFile.getPath() + ".tmp").delete();
                return true;
            }
            saveState(stateFile);
            if (ctl.stopRequested()) return false;
            Throwable le = lastErr;
            throw new IOException(le != null ? String.valueOf(le.getMessage())
                    : "не все части загружены");
        }

        /** Снимок под замком, затем fsync данных, и только потом состояние: состояние
         *  никогда не обгоняет данные на диске. */
        void saveState(File stateFile) throws IOException {
            List<long[]> snap = new ArrayList<>();
            synchronized (this) {
                for (Seg s : segs) snap.add(new long[]{s.start, s.end, s.written});
            }
            ch.force(false);
            SegmentedFetch.saveState(stateFile, url, meta, snap);
        }

        void work(int id) {
            int attempts = 0;
            while (true) {
                if (fatal.get() != null || ctl.stopRequested()) return;
                if (id >= limit.get()) return;                 // сервер ограничил соединения
                Seg s = next(id);
                if (s == null) {
                    if (allDone()) return;
                    if (!sleep(250)) return;                    // ждём, пока кто-то вернёт кусок
                    continue;
                }
                try {
                    copy(s);
                    free(s);
                    attempts = 0;
                } catch (ChangedException | NoRangeException e) {
                    free(s);
                    fatal.compareAndSet(null, e);
                    return;
                } catch (IOException e) {
                    free(s);
                    lastErr = e;
                    attempts++;
                    if (e instanceof ServerLimitException) {
                        limit.updateAndGet(v -> Math.max(1, v - 1));
                    }
                    if (attempts >= MAX_ATTEMPTS) return;       // поток сдаётся, его кусок заберут другие
                    if (!sleep(Math.min(16000L, 1000L << (attempts - 1)))) return;
                }
            }
        }

        /** Берём свободный кусок или отрезаем половину самого длинного чужого остатка. */
        synchronized Seg next(int id) {
            for (Seg s : segs) {
                if (s.owner < 0 && s.written < s.end) {
                    s.owner = id;
                    s.pos = s.written;
                    return s;
                }
            }
            Seg best = null;
            long bestRem = 0;
            for (Seg s : segs) {
                if (s.owner >= 0) {
                    long rem = s.end - s.pos;
                    if (rem > bestRem) { bestRem = rem; best = s; }
                }
            }
            if (best == null || bestRem < 2 * MIN_SPLIT) return null;
            long mid = best.pos + bestRem / 2;
            Seg ns = new Seg(mid, best.end, mid);
            ns.owner = id;
            best.end = mid;
            segs.add(ns);
            return ns;
        }

        synchronized void free(Seg s) {
            s.owner = -1;
            s.pos = s.written;
        }

        synchronized boolean allDone() {
            for (Seg s : segs) if (s.written < s.end) return false;
            return true;
        }

        boolean sleep(long ms) {
            long until = System.currentTimeMillis() + ms;
            while (true) {
                if (ctl.stopRequested() || fatal.get() != null) return false;
                long left = until - System.currentTimeMillis();
                if (left <= 0) return true;
                try {
                    Thread.sleep(Math.min(200, left));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }

        String validator() {
            if (meta.etag != null && !meta.etag.startsWith("W/")) return meta.etag;
            return meta.lastModified;
        }

        /** Качает кусок s до конца (или до остановки) одним соединением. */
        void copy(Seg s) throws IOException {
            HttpURLConnection c = null;
            InputStream in = null;
            byte[] buf = new byte[CHUNK];
            try {
                long from;
                synchronized (this) {
                    from = s.written;
                    s.pos = s.written;
                }
                String ifr = validator();
                c = open(url, headers, "bytes=" + from + "-", ifr);
                int code = c.getResponseCode();
                if (code == 429 || code == 503) {
                    throw new ServerLimitException("HTTP " + code + ": сервер ограничил соединения");
                }
                if (code == 200 && ifr != null) {
                    throw new ChangedException("файл на сервере изменился");
                }
                if (code != 206) {
                    if (code >= 400) throw new IOException("HTTP " + code);
                    throw new NoRangeException("сервер не поддерживает докачку (HTTP " + code + ")");
                }
                String cr = c.getHeaderField("Content-Range");
                if (parseStart(cr) != from) throw new IOException("сервер вернул другой диапазон");
                if (parseTotal(cr) != meta.total) throw new ChangedException("размер файла на сервере изменился");

                in = c.getInputStream();
                while (true) {
                    if (ctl.stopRequested()) return;
                    long off;
                    long want;
                    synchronized (this) {
                        want = Math.min(CHUNK, s.end - s.pos);
                        if (want <= 0) break;
                        off = s.pos;
                        s.pos += want;
                    }
                    int got = readFully(in, buf, (int) want);
                    if (got > 0) writeFully(buf, got, off);
                    synchronized (this) {
                        s.written = off + got;
                        if (got < want) s.pos = s.written;          // недочитанное вернём в очередь
                    }
                    long r = received.addAndGet(got);
                    if (prog != null) prog.onBytes(r);
                    if (got < want) throw new IOException("соединение оборвалось");
                }
            } finally {
                if (in != null) { try { in.close(); } catch (Exception ignored) {} }
                if (c != null) c.disconnect();
            }
        }

        void writeFully(byte[] b, int n, long off) throws IOException {
            ByteBuffer bb = ByteBuffer.wrap(b, 0, n);
            long p = off;
            while (bb.hasRemaining()) {
                int w = ch.write(bb, p);
                p += w;
            }
        }
    }

    static int readFully(InputStream in, byte[] b, int n) throws IOException {
        int t = 0;
        while (t < n) {
            int r = in.read(b, t, n - t);
            if (r < 0) break;
            t += r;
        }
        return t;
    }

    private SegmentedFetch() {}
}
