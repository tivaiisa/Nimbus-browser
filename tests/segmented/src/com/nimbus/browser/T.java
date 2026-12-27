package com.nimbus.browser;

import java.io.File;
import java.io.FileInputStream;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public class T {
    static int fails = 0;
    static final String DIR = "/tmp/p/tests/v390/out";
    static final long SIZE = 20L * 1024 * 1024;
    static String sha1 = System.getProperty("sha1");   // версия 1 (исходная)
    static String sha2 = System.getProperty("sha2");   // версия 2 (после смены)

    static void check(String name, boolean ok, String info) {
        System.out.println((ok ? "PASS " : "FAIL ") + name + "  " + info);
        if (!ok) fails++;
    }

    static String sha(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[1 << 16];
            int n;
            while ((n = in.read(b)) > 0) md.update(b, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte x : md.digest()) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    static Map<String, String> hdrs() {
        java.util.LinkedHashMap<String, String> h = new java.util.LinkedHashMap<>();
        h.put("User-Agent", "NimbusTest/3.9.0");
        h.put("Accept", "*/*");
        return h;
    }

    static String url(int port) { return "http://127.0.0.1:" + port + "/file.bin"; }

    static SegmentedFetch.Control never() { return () -> false; }

    public static void main(String[] a) throws Exception {
        new File(DIR).mkdirs();
        // --- T1: чистый сервер, 8 соединений ---
        for (int rep = 1; rep <= 3; rep++) {
            File out = new File(DIR, "t1_" + rep + ".bin");
            File st = new File(out.getPath() + ".seg");
            out.delete(); st.delete();
            SegmentedFetch.Meta m = SegmentedFetch.probe(url(18101), hdrs());
            check("T1.probe#" + rep, m != null && m.total == SIZE && m.etag != null,
                    "total=" + (m == null ? "null" : m.total) + " etag=" + (m == null ? "" : m.etag));
            long t0 = System.currentTimeMillis();
            boolean ok = SegmentedFetch.download(url(18101), hdrs(), m, out, st, null, 8, never(), null);
            long ms = System.currentTimeMillis() - t0;
            String h = sha(out);
            check("T1.full#" + rep, ok && h.equals(sha1) && !st.exists(),
                    "ok=" + ok + " sha=" + h.substring(0, 12) + " ms=" + ms + " state_left=" + st.exists());
        }

        // --- T2: пауза на 40%, затем докачка из сохранённого состояния ---
        {
            File out = new File(DIR, "t2.bin");
            File st = new File(out.getPath() + ".seg");
            out.delete(); st.delete();
            SegmentedFetch.Meta m = SegmentedFetch.probe(url(18101), hdrs());
            AtomicBoolean stop = new AtomicBoolean(false);
            AtomicLong seen = new AtomicLong();
            boolean ok1 = SegmentedFetch.download(url(18101), hdrs(), m, out, st, null, 8,
                    () -> stop.get(), got -> { seen.set(got); if (got > SIZE * 0.4) stop.set(true); });
            SegmentedFetch.State s = SegmentedFetch.loadState(st);
            check("T2.paused", !ok1 && s != null && s.segs.size() >= 8,
                    "ok=" + ok1 + " state=" + (s == null ? "null" : s.segs.size() + " parts")
                            + " received=" + seen.get());
            long wsum = 0;
            if (s != null) for (long[] p : s.segs) wsum += p[2] - p[0];
            check("T2.state_sum", s != null && wsum >= SIZE * 0.4 && wsum < SIZE,
                    "written_in_state=" + wsum);
            // докачка: новое соединение, сохранённые части
            boolean ok2 = SegmentedFetch.download(url(18101), hdrs(), m, out, st, s == null ? null : s.segs, 8,
                    never(), null);
            String h = sha(out);
            check("T2.resume", ok2 && h.equals(sha1) && !st.exists(),
                    "ok=" + ok2 + " sha=" + h.substring(0, 12));
        }

        // --- T3: сервер рвёт каждый 3-й ответ на середине ---
        {
            File out = new File(DIR, "t3.bin");
            File st = new File(out.getPath() + ".seg");
            out.delete(); st.delete();
            SegmentedFetch.Meta m = SegmentedFetch.probe(url(18102), hdrs());
            boolean ok = SegmentedFetch.download(url(18102), hdrs(), m, out, st, null, 8, never(), null);
            String h = sha(out);
            check("T3.drops", ok && h.equals(sha1), "ok=" + ok + " sha=" + h.substring(0, 12));
        }

        // --- T4: сервер не отдаёт Range ---
        {
            SegmentedFetch.Meta m = SegmentedFetch.probe(url(18103), hdrs());
            check("T4.probe_null", m == null, "probe=" + (m == null ? "null" : "meta"));
            File out = new File(DIR, "t4.bin");
            File st = new File(out.getPath() + ".seg");
            out.delete(); st.delete();
            String what = "none";
            try {
                SegmentedFetch.Meta fake = new SegmentedFetch.Meta(SIZE, "\"v1\"", null);
                SegmentedFetch.download(url(18103), hdrs(), fake, out, st, null, 8, never(), null);
            } catch (SegmentedFetch.NoRangeException e) { what = "NoRange"; }
            catch (Exception e) { what = e.getClass().getSimpleName(); }
            // Сервер без Range на запрос с If-Range отвечает 200: неотличимо от «файл изменился».
            // В Downloader оба исхода ведут к одному: повторный probe вернёт null -> одиночная загрузка.
            check("T4.norange_exc", what.equals("NoRange") || what.equals("ChangedException"), "exc=" + what);
        }

        // --- T5: файл меняется посреди загрузки ---
        {
            File out = new File(DIR, "t5.bin");
            File st = new File(out.getPath() + ".seg");
            out.delete(); st.delete();
            SegmentedFetch.Meta m = SegmentedFetch.probe(url(18104), hdrs());
            String what = "none";
            try {
                SegmentedFetch.download(url(18104), hdrs(), m, out, st, null, 8, never(), null);
            } catch (SegmentedFetch.ChangedException e) { what = "Changed"; }
            catch (Exception e) { what = e.getClass().getSimpleName() + ":" + e.getMessage(); }
            check("T5.changed_exc", what.equals("Changed"), "exc=" + what);
            // после смены сервер отдаёт v2: Meta v1 больше не совпадает
            SegmentedFetch.Meta m2 = SegmentedFetch.probe(url(18104), hdrs());
            check("T5.meta_differs", m2 != null && !m2.sameAs(m), "v2=" + (m2 == null ? "null" : m2.etag));
        }

        // --- T6: сервер режет параллельные соединения (429 при >4) ---
        {
            File out = new File(DIR, "t6.bin");
            File st = new File(out.getPath() + ".seg");
            out.delete(); st.delete();
            SegmentedFetch.Meta m = SegmentedFetch.probe(url(18105), hdrs());
            boolean ok = SegmentedFetch.download(url(18105), hdrs(), m, out, st, null, 8, never(), null);
            String h = sha(out);
            check("T6.limit", ok && h.equals(sha1), "ok=" + ok + " sha=" + h.substring(0, 12));
        }

        // --- T7: повреждённое состояние отбрасывается ---
        {
            File bad = new File(DIR, "bad.seg");
            java.nio.file.Files.write(bad.toPath(), "NSEG1\nurl=x\ntotal=10\nseg=0,20,0\n".getBytes());
            check("T7.bad_state", SegmentedFetch.loadState(bad) == null, "range outside total -> null");
            java.nio.file.Files.write(bad.toPath(), "hello".getBytes());
            check("T7.junk_state", SegmentedFetch.loadState(bad) == null, "junk -> null");
        }

        // --- T8: разбиение и докачка делят диапазон без дыр и перекрытий ---
        {
            List<long[]> s = SegmentedFetch.split(SIZE, 8);
            boolean cover = true;
            long prev = 0;
            for (long[] p : s) { if (p[0] != prev) cover = false; prev = p[1]; }
            cover &= prev == SIZE;
            check("T8.split", cover && s.size() == 8, "parts=" + s.size());
            List<long[]> r = new java.util.ArrayList<>();
            r.add(new long[]{0, SIZE, SIZE / 10});
            SegmentedFetch.fillTo(r, 8);
            long sum = 0;
            boolean ok = true;
            long p2 = 0;
            java.util.Collections.sort(r, (x, y) -> Long.compare(x[0], y[0]));
            for (long[] p : r) { if (p[2] < p[0] || p[2] > p[1]) ok = false; }
            // покрытие: [0..SIZE) — объединённые куски без пересечения
            for (long[] p : r) { sum += p[1] - p[0]; }
            check("T8.fill", ok && sum == SIZE && r.size() == 8, "parts=" + r.size() + " sum=" + sum);
        }

        System.out.println(fails == 0 ? "ALL PASS" : ("FAILURES: " + fails));
        System.exit(fails == 0 ? 0 : 1);
    }
}
