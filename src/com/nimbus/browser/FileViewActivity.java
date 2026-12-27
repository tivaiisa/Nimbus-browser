package com.nimbus.browser;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.MediaController;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

/**
 * 3.8.6: просмотр файлов внутри Nimbus.
 * Картинки, SVG, HTML и текст показывает WebView; таблицы (xls, xlsx, xlsm, xlsb, ods, csv, tsv)
 * разбирает SheetJS (res/raw/sheetjs_xlsx.js, Apache-2.0); PDF рисует PdfRenderer;
 * видео и аудио — VideoView; Word .docx конвертирует mammoth (res/raw/mammoth_docx.js, BSD-2).
 * Файл WebView получает не по пути, а через перехват запроса на адрес nimbus-view.local,
 * поэтому доступа к файловой системе у страницы нет (allowFileAccess выключен).
 * Открывается из «Загрузок» (кнопка «Открыть»), из меню «Открыть файл» и через «Открыть с помощью».
 */
public class FileViewActivity extends Activity {

    public enum Kind { IMAGE, SVG, HTML, TEXT, SHEET, DOCX, PDF, VIDEO, AUDIO, NONE }

    public static final String EXTRA_NAME = "view_name";
    public static final String EXTRA_MIME = "view_mime";

    static final String HOST = "https://nimbus-view.local";
    static final String FILE_URL = HOST + "/file";
    static final String SHEET_ORIGIN = HOST + "/";
    private static final int REQ_PICK = 0xF1E6;
    private static final int MAX_PDF_PAGES = 200;

    private Uri uri;
    private String name = "";
    private String mime = "";
    private Kind kind = Kind.NONE;

    private FrameLayout body;
    private TextView titleView;
    private WebView web;
    private VideoView video;

    // PDF: страницы рисуются по мере прокрутки, видимые держим в памяти, остальные освобождаем
    private PdfRenderer pdf;
    private ParcelFileDescriptor pdfFd;
    private ScrollView pdfScroll;
    private LinearLayout pdfCol;
    private ImageView[] pdfViews;
    private Bitmap[] pdfBmps;
    private int[] pdfH;
    private int pdfW;

    /** Вид файла по расширению, а если его нет — по MIME. NONE — внутри Nimbus не открывается. */
    public static Kind kindOf(String name, String mime) {
        switch (ext(name)) {
            case "png": case "jpg": case "jpeg": case "gif": case "webp": case "bmp":
            case "avif": case "ico":
                return Kind.IMAGE;
            case "svg":
                return Kind.SVG;
            case "html": case "htm": case "xhtml":
                return Kind.HTML;
            case "txt": case "md": case "json": case "xml": case "log": case "ini":
            case "yaml": case "yml":
                return Kind.TEXT;
            case "xls": case "xlsx": case "xlsm": case "xlsb": case "ods": case "csv": case "tsv":
                return Kind.SHEET;
            case "docx":
                return Kind.DOCX;
            case "pdf":
                return Kind.PDF;
            case "mp4": case "webm": case "3gp": case "m4v":
                return Kind.VIDEO;
            case "mp3": case "m4a": case "aac": case "ogg": case "oga": case "opus":
            case "wav": case "flac":
                return Kind.AUDIO;
            default:
                break;
        }
        String m = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
        if (m.startsWith("image/svg")) return Kind.SVG;
        if (m.startsWith("image/")) return Kind.IMAGE;
        if (m.equals("text/html")) return Kind.HTML;
        if (m.equals("application/pdf")) return Kind.PDF;
        if (m.contains("wordprocessingml")) return Kind.DOCX;
        if (m.startsWith("video/")) return Kind.VIDEO;
        if (m.startsWith("audio/")) return Kind.AUDIO;
        if (m.equals("text/plain") || m.equals("application/json") || m.equals("application/xml")
                || m.equals("text/xml")) return Kind.TEXT;
        if (m.equals("text/csv") || m.contains("spreadsheet") || m.contains("ms-excel")
                || m.contains("opendocument.spreadsheet")) return Kind.SHEET;
        return Kind.NONE;
    }

    private static String ext(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String imageMime(String e) {
        switch (e) {
            case "jpg": case "jpeg": return "image/jpeg";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            case "bmp": return "image/bmp";
            case "avif": return "image/avif";
            case "ico": return "image/x-icon";
            default: return "image/png";
        }
    }

    @Override
    protected void onCreate(Bundle b) {
        Ui.actTheme(this);
        super.onCreate(b);
        getWindow().setStatusBarColor(Ui.SURF);
        getWindow().setNavigationBarColor(Ui.SURF);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        // 3.8.8: edge-to-edge (targetSdk 36): шапка «Закрыть / Другим» не заезжает под строку состояния,
        // содержимое не уходит под навигационную панель
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(0, insets.getSystemWindowInsetTop(), 0, insets.getSystemWindowInsetBottom());
            return insets;
        });

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Ui.SURF);
        bar.setPadding(dp(8), dp(6), dp(8), dp(6));

        TextView close = barButton("Закрыть");
        titleView = new TextView(this);
        titleView.setTextColor(Ui.TXT);
        titleView.setTextSize(15);
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        titleView.setPadding(dp(10), 0, dp(10), 0);
        TextView other = barButton("Другим");
        bar.addView(close);
        bar.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(other);
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        body = new FrameLayout(this);
        root.addView(body, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        close.setOnClickListener(v -> finish());
        other.setOnClickListener(v -> openExternal());

        Intent in = getIntent();
        Uri u = in == null ? null : in.getData();
        if (u == null) {
            pickFile();
            return;
        }
        open(u, in.getStringExtra(EXTRA_NAME), in.getStringExtra(EXTRA_MIME));
    }

    private TextView barButton(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Ui.ACC);
        t.setTextSize(14);
        t.setPadding(dp(12), dp(8), dp(12), dp(8));
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private void pickFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (Exception e) {
            showError("Не нашёлся системный выбор файла");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK) return;
        if (res != RESULT_OK || data == null || data.getData() == null) {
            if (uri == null) finish();
            return;
        }
        open(data.getData(), null, null);
    }

    private void open(Uri u, String n, String m) {
        uri = u;
        name = (n != null && !n.isEmpty()) ? n : displayName(u);
        String t = m != null ? m : safeType(u);
        mime = t == null ? "" : t;
        kind = kindOf(name, mime);
        titleView.setText(name);
        releaseVideo();
        releasePdf();
        body.removeAllViews();
        body.setBackgroundColor(Color.TRANSPARENT);
        switch (kind) {
            case NONE:
                showError("Этот формат пока не открывается внутри Nimbus.\nНажмите «Другим», чтобы открыть его в другом приложении.");
                break;
            case DOCX:
                showWeb();
                web.loadDataWithBaseURL(SHEET_ORIGIN, readRaw(R.raw.docx_view),
                        "text/html", "utf-8", null);
                break;
            case PDF:
                showPdf();
                break;
            case VIDEO:
            case AUDIO:
                showMedia();
                break;
            case SHEET:
                showWeb();
                // 3.8.8: расширение передаём шаблону, чтобы повреждённый xlsx не показывался как текст
                web.loadDataWithBaseURL(SHEET_ORIGIN,
                        readRaw(R.raw.sheet_view).replace("__NIMBUS_EXT__", sheetExt()),
                        "text/html", "utf-8", null);
                break;
            default:
                showWeb();
                web.loadUrl(FILE_URL);
                break;
        }
        NimbusApp.add(this, "просмотр: " + kind + " · " + name);
    }

    /** Расширение для шаблона таблиц: только латиница и цифры, не длиннее 5 символов. */
    private String sheetExt() {
        String e = ext(name);
        return e.matches("[a-z0-9]{1,5}") ? e : "";
    }

    private String safeType(Uri u) {
        try {
            return getContentResolver().getType(u);
        } catch (Exception e) {
            return null;
        }
    }

    private String displayName(Uri u) {
        try (Cursor c = getContentResolver().query(u,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.isEmpty()) return n;
            }
        } catch (Exception ignored) {}
        String p = u.getLastPathSegment();
        return p == null ? "файл" : p;
    }

    // ---------- WebView: картинки, SVG, HTML, текст, таблицы ----------

    private void showWeb() {
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        // JS нужен только HTML-страницам и таблицам (SheetJS); картинкам и тексту он не нужен
        s.setJavaScriptEnabled(kind == Kind.HTML || kind == Kind.SHEET || kind == Kind.DOCX);
        s.setDomStorageEnabled(false);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        web.setBackgroundColor(kind == Kind.IMAGE ? 0xFF1A1A1A
                : (kind == Kind.SHEET ? Ui.BG : Color.WHITE));
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return serve(r.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (HOST.equals(origin(u))) return false;
                String sc = u.getScheme();
                if ("http".equals(sc) || "https".equals(sc)) {
                    // ссылки из файла открываем в браузере, а не внутри просмотра
                    Intent i = new Intent(FileViewActivity.this, MainActivity.class)
                            .setAction(Intent.ACTION_VIEW)
                            .setData(u)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try { startActivity(i); } catch (Exception ignored) {}
                }
                return true;
            }
        });
        body.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private static String origin(Uri u) {
        return u.getScheme() + "://" + u.getHost();
    }

    /** Ответ на запрос страницы: сам файл, библиотека таблиц или 404. Сеть для nimbus-view.local не нужна. */
    private WebResourceResponse serve(Uri u) {
        try {
            if (!HOST.equals(origin(u))) return notFound();
            String path = u.getPath() == null ? "" : u.getPath();
            if ("/file".equals(path)) {
                InputStream in = getContentResolver().openInputStream(uri);
                if (in == null) return notFound();
                return new WebResourceResponse(webMime(), kind == Kind.TEXT ? "utf-8" : null, in);
            }
            if ("/lib/sheetjs.js".equals(path)) {
                return new WebResourceResponse("application/javascript", "utf-8",
                        getResources().openRawResource(R.raw.sheetjs_xlsx));
            }
            if ("/lib/mammoth.js".equals(path)) {
                return new WebResourceResponse("application/javascript", "utf-8",
                        getResources().openRawResource(R.raw.mammoth_docx));
            }
        } catch (Exception ignored) {}
        return notFound();
    }

    private String webMime() {
        switch (kind) {
            case SVG: return "image/svg+xml";
            case HTML: return "text/html";
            case TEXT: return "text/plain";
            case IMAGE: return imageMime(ext(name));
            default: return "application/octet-stream";
        }
    }

    private static WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null,
                new ByteArrayInputStream(new byte[0]));
    }

    private String readRaw(int resId) {
        try (InputStream in = getResources().openRawResource(resId)) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        } catch (IOException e) {
            return "";
        }
    }

    // ---------- PDF ----------

    private void showPdf() {
        try {
            pdfFd = getContentResolver().openFileDescriptor(uri, "r");
            if (pdfFd == null) throw new IOException("нет доступа к файлу");
            pdf = new PdfRenderer(pdfFd);
            int n = Math.min(pdf.getPageCount(), MAX_PDF_PAGES);
            if (n == 0) { showError("В PDF нет страниц"); return; }
            pdfW = getResources().getDisplayMetrics().widthPixels;
            int inner = pdfW - dp(16);
            pdfViews = new ImageView[n];
            pdfBmps = new Bitmap[n];
            pdfH = new int[n];
            pdfCol = new LinearLayout(this);
            pdfCol.setOrientation(LinearLayout.VERTICAL);
            pdfCol.setPadding(dp(8), dp(8), dp(8), dp(8));
            for (int i = 0; i < n; i++) {
                PdfRenderer.Page p = pdf.openPage(i);
                float ratio = p.getHeight() / (float) p.getWidth();
                p.close();
                pdfH[i] = Math.round(inner * ratio);
                ImageView iv = new ImageView(this);
                iv.setBackgroundColor(Color.WHITE);
                iv.setScaleType(ImageView.ScaleType.FIT_XY);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, pdfH[i]);
                lp.bottomMargin = dp(8);
                pdfCol.addView(iv, lp);
                pdfViews[i] = iv;
            }
            pdfScroll = new ScrollView(this);
            pdfScroll.setBackgroundColor(0xFF525659);
            pdfScroll.addView(pdfCol);
            body.addView(pdfScroll, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            pdfScroll.getViewTreeObserver().addOnScrollChangedListener(this::renderVisiblePdf);
            pdfScroll.post(this::renderVisiblePdf);
        } catch (Exception e) {
            showError("PDF не открылся (" + e.getClass().getSimpleName() + ")");
        }
    }

    /** Рисует страницы, которые видны или рядом с экраном; остальные освобождает. */
    private void renderVisiblePdf() {
        if (pdf == null || pdfViews == null || pdfScroll == null) return;
        int top = pdfScroll.getScrollY();
        int h = pdfScroll.getHeight();
        int bottom = top + h;
        for (int i = 0; i < pdfViews.length; i++) {
            View v = pdfViews[i];
            boolean vis = v.getBottom() > top - h && v.getTop() < bottom + h;
            if (vis && pdfBmps[i] == null) {
                pdfBmps[i] = renderPage(i);
                if (pdfBmps[i] != null) v.setBackgroundColor(Color.WHITE);
                ((ImageView) v).setImageBitmap(pdfBmps[i]);
            } else if (!vis && pdfBmps[i] != null) {
                ((ImageView) v).setImageBitmap(null);
                pdfBmps[i].recycle();
                pdfBmps[i] = null;
            }
        }
    }

    private Bitmap renderPage(int i) {
        try {
            PdfRenderer.Page p = pdf.openPage(i);
            Bitmap b = Bitmap.createBitmap(pdfW - dp(16), pdfH[i], Bitmap.Config.ARGB_8888);
            b.eraseColor(Color.WHITE);
            p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            p.close();
            return b;
        } catch (Exception e) {
            return null;
        }
    }

    // ---------- видео и аудио ----------

    private void showMedia() {
        body.setBackgroundColor(Color.BLACK);
        video = new VideoView(this);
        MediaController mc = new MediaController(this);
        mc.setAnchorView(video);
        video.setMediaController(mc);
        video.setOnPreparedListener(mp -> video.start());
        video.setOnErrorListener((mp, what, extra) -> {
            showError("Не удалось воспроизвести: " + name);
            return true;
        });
        body.addView(video, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));
        video.setVideoURI(uri);
    }

    // ---------- общее ----------

    private void showError(String text) {
        body.removeAllViews();
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Ui.TXT2);
        t.setTextSize(15);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(24), dp(24), dp(24), dp(24));
        body.addView(t, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));
    }

    private void openExternal() {
        if (uri == null) return;
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(uri, mime == null || mime.isEmpty() ? "*/*" : mime);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(i, "Открыть в…"));
        } catch (Exception e) {
            Toast.makeText(this, "Нет приложения для этого файла", Toast.LENGTH_SHORT).show();
        }
    }

    private void releaseVideo() {
        if (video != null) {
            try { video.stopPlayback(); } catch (Exception ignored) {}
            video = null;
        }
    }

    private void releasePdf() {
        if (pdfBmps != null) {
            for (int i = 0; i < pdfBmps.length; i++) {
                if (pdfBmps[i] != null) { pdfBmps[i].recycle(); pdfBmps[i] = null; }
            }
        }
        pdfViews = null;
        pdfBmps = null;
        pdfScroll = null;
        pdfCol = null;
        if (pdf != null) { try { pdf.close(); } catch (Exception ignored) {} pdf = null; }
        if (pdfFd != null) { try { pdfFd.close(); } catch (IOException ignored) {} pdfFd = null; }
    }

    @Override
    protected void onDestroy() {
        releaseVideo();
        releasePdf();
        if (web != null) {
            web.stopLoading();
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
