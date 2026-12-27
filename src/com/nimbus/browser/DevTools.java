package com.nimbus.browser;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;

/**
 * 3.8.7: инспектор страницы на телефоне — «как DevTools на ПК».
 * Дерево элементов (раскрывается и сворачивается), режим «Выбрать» (тап по элементу
 * на странице), подробности элемента (селектор, размеры, атрибуты, стили, HTML) и консоль.
 * Веб-отладка Chromium остаётся выключенной: страница получает только наш скрипт
 * (res/raw/inspector.js), открытого порта и моста к приложению нет.
 * Выбор элемента передаётся через консоль страницы (префикс nimbus-insp|), без моста.
 */
public final class DevTools {

    private static final int MAX_CONSOLE = 300;
    private static final String PICK_PREFIX = "nimbus-insp|pick|";
    private static String injectedJs;          // res/raw/inspector.js, читается один раз
    private static DevTools active;            // открытая панель (одна на приложение)

    private final MainActivity act;
    private final FrameLayout parent;
    private FrameLayout panel;
    private ScrollView svTree, svEl, svCon;
    private LinearLayout treeBox, elBox, conBox;
    private TextView pickBtn, tabTree, tabEl, tabCon, statusView;
    private WebView target;
    private Tab targetTab;
    private JSONObject tree;
    private final HashSet<Integer> collapsed = new HashSet<>();
    private int selectedNid = -1;
    private boolean picking = false;
    private int treeTotal = 0;
    private boolean treeTruncated = false;

    public DevTools(MainActivity act, FrameLayout parent) {
        this.act = act;
        this.parent = parent;
    }

    /** Вызывается из MainActivity.handleBack: true — панель закрыта, кнопку «назад» поглотили. */
    public boolean isOpen() {
        return panel != null && panel.getParent() != null;
    }

    /** Открыть инспектор для вкладки. */
    public void open(Tab t) {
        if (t == null || t.web == null) {
            Toast.makeText(act, "Вкладка выгружена — откройте её и повторите", Toast.LENGTH_SHORT).show();
            return;
        }
        if (active != null && active != this) active.close();
        active = this;
        target = t.web;
        targetTab = t;
        if (panel == null) build();
        if (panel.getParent() == null) {
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (int) (act.getResources().getDisplayMetrics().heightPixels * 0.62f),
                    Gravity.BOTTOM);
            parent.addView(panel, lp);
        }
        showTab(0);
        refreshTree();
    }

    /** Закрыть: снять подсветку и режим выбора на странице. */
    public void close() {
        if (target != null) {
            run("window.__nimInsp && window.__nimInsp.pick(false);"
                    + "window.__nimInsp && window.__nimInsp.highlight(-1);", null);
        }
        if (panel != null && panel.getParent() != null) parent.removeView(panel);
        if (active == this) active = null;
        target = null;
        targetTab = null;
        picking = false;
    }

    // ---------- связь с консолью страницы (вызывается из TabManager) ----------

    /** true — сообщение служебное (выбор элемента), в консоль его не пишем. */
    public static boolean onConsole(Tab t, ConsoleMessage m) {
        String msg = m.message();
        if (msg != null && msg.startsWith(PICK_PREFIX)) {
            DevTools d = active;
            if (d != null && d.targetTab == t) {
                try { d.picked(Integer.parseInt(msg.substring(PICK_PREFIX.length()))); }
                catch (NumberFormatException ignored) {}
            }
            return true;
        }
        if (t == null) return false;
        String level;
        switch (m.messageLevel()) {
            case ERROR: level = "error"; break;
            case WARNING: level = "warn"; break;
            default: level = "log";
        }
        String line = msg == null ? "" : msg;
        synchronized (t.console) {
            t.console.add(new String[]{level, line});
            while (t.console.size() > MAX_CONSOLE) t.console.remove(0);
        }
        DevTools d = active;
        if (d != null && d.targetTab == t && d.conBox != null && d.svCon.getVisibility() == View.VISIBLE) {
            d.addConsoleLine(level, line);
        }
        return false;
    }

    // ---------- JS на странице ----------

    private static String injected(Context c) {
        if (injectedJs != null) return injectedJs;
        try (InputStream in = c.getResources().openRawResource(R.raw.inspector)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            injectedJs = bo.toString("UTF-8");
        } catch (IOException e) {
            injectedJs = "";
        }
        return injectedJs;
    }

    private void run(String expr, android.webkit.ValueCallback<String> cb) {
        if (target == null) return;
        try {
            target.evaluateJavascript(injected(act) + ";" + expr, cb);
        } catch (Exception e) {
            setStatus("Страница недоступна");
        }
    }

    private static Object decode(String value) throws Exception {
        // evaluateJavascript отдаёт JSON-строку в кавычках: «"{...}"»
        return new JSONTokener(value).nextValue();
    }

    // ---------- дерево ----------

    private void refreshTree() {
        if (target == null) return;
        setStatus("Читаю страницу…");
        run("window.__nimInsp.dump()", value -> {
            try {
                JSONObject o = new JSONObject((String) decode(value));
                tree = o.optJSONObject("tree");
                treeTotal = o.optInt("total");
                treeTruncated = o.optBoolean("truncated");
                renderTree();
            } catch (Exception e) {
                setStatus("Не удалось прочитать страницу");
            }
        });
    }

    private void renderTree() {
        treeBox.removeAllViews();
        if (tree != null) addNode(tree);
        setStatus("Элементов: " + treeTotal + (treeTruncated ? " (показаны не все — лимит)" : ""));
    }

    private void addNode(JSONObject n) {
        int id = n.optInt("n");
        int depth = n.optInt("d");
        JSONArray kids = n.optJSONArray("c");
        boolean hasKids = kids != null && kids.length() > 0;
        boolean closed = collapsed.contains(id);

        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(4 + depth * 12), dp(2), dp(8), dp(2));
        row.setBackgroundColor(id == selectedNid ? 0x33FA3E1E : 0x00000000);

        TextView twist = mono(hasKids ? (closed ? "▸" : "▾") : " ");
        twist.setPadding(dp(4), dp(6), dp(10), dp(6));
        twist.setTextColor(Ui.TXT2);
        if (hasKids) twist.setOnClickListener(v -> {
            if (!collapsed.remove(id)) collapsed.add(id);
            renderTree();
        });
        row.addView(twist);

        String txt = n.optString("x");
        TextView name = mono("<" + n.optString("l") + ">" + (txt.isEmpty() ? "" : "  " + txt));
        name.setTextColor(Ui.TXT);
        name.setSingleLine(true);
        name.setPadding(0, dp(6), 0, dp(6));
        name.setOnClickListener(v -> select(id));
        row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        treeBox.addView(row);

        if (hasKids && !closed) {
            for (int i = 0; i < kids.length(); i++) addNode(kids.optJSONObject(i));
        }
    }

    // ---------- выбор и подробности ----------

    private void select(int id) {
        selectedNid = id;
        run("window.__nimInsp.highlight(" + id + ")", null);
        run("window.__nimInsp.details(" + id + ")", value -> {
            try {
                JSONObject o = new JSONObject((String) decode(value));
                if (o.has("error")) { showElHint(o.optString("error")); return; }
                renderDetails(o);
                showTab(1);
            } catch (Exception e) {
                showElHint("Не удалось прочитать элемент");
            }
        });
    }

    private void picked(int nid) {
        setPick(false);
        select(nid);
        refreshTree();
    }

    private void setPick(boolean on) {
        picking = on;
        pickBtn.setTextColor(on ? Ui.ACC : Ui.TXT2);
        pickBtn.setText(on ? "Выбор…" : "Выбрать");
        run("window.__nimInsp.pick(" + on + ")", null);
    }

    private void showElHint(String text) {
        elBox.removeAllViews();
        TextView t = new TextView(act);
        t.setText(text);
        t.setTextColor(Ui.TXT2);
        t.setTextSize(14);
        t.setPadding(dp(16), dp(16), dp(16), dp(16));
        elBox.addView(t);
    }

    private void renderDetails(JSONObject o) {
        elBox.removeAllViews();
        final String html = o.optString("html");
        final String sel = o.optString("selector");

        elBox.addView(section("Элемент"));
        elBox.addView(text(o.optString("tag"), Ui.TXT, true));

        elBox.addView(section("Селектор (тап — скопировать)"));
        TextView s = text(sel, Ui.ACC, false);
        s.setOnClickListener(v -> copy("Селектор", sel));
        elBox.addView(s);

        JSONArray r = o.optJSONArray("rect");
        if (r != null && r.length() == 4) {
            elBox.addView(section("Положение и размер"));
            elBox.addView(text("x " + r.optInt(0) + "  y " + r.optInt(1)
                    + "  ·  " + r.optInt(2) + " × " + r.optInt(3) + " px", Ui.TXT, false));
        }

        JSONArray attrs = o.optJSONArray("attrs");
        if (attrs != null && attrs.length() > 0) {
            elBox.addView(section("Атрибуты"));
            for (int i = 0; i < attrs.length(); i++) {
                JSONArray a = attrs.optJSONArray(i);
                if (a == null) continue;
                elBox.addView(text(a.optString(0) + " = " + a.optString(1), Ui.TXT, false));
            }
        }

        JSONArray styles = o.optJSONArray("styles");
        if (styles != null) {
            elBox.addView(section("Стили (вычисленные)"));
            for (int i = 0; i < styles.length(); i++) {
                JSONArray p = styles.optJSONArray(i);
                if (p == null) continue;
                elBox.addView(text(p.optString(0) + ": " + p.optString(1), Ui.TXT, false));
            }
        }

        elBox.addView(section("HTML (тап — скопировать)"));
        TextView h = text(html, Ui.TXT2, false);
        h.setOnClickListener(v -> copy("HTML", html));
        elBox.addView(h);
    }

    // ---------- консоль ----------

    private void renderConsole() {
        conBox.removeAllViews();
        if (targetTab == null) return;
        ArrayList<String[]> copy;
        synchronized (targetTab.console) { copy = new ArrayList<>(targetTab.console); }
        for (String[] l : copy) addConsoleLine(l[0], l[1]);
        if (copy.isEmpty()) {
            TextView t = text("Сообщений пока нет", Ui.TXT2, false);
            conBox.addView(t);
        }
    }

    private void addConsoleLine(String level, String line) {
        TextView t = mono(line);
        t.setTextColor("error".equals(level) ? Ui.ERR : "warn".equals(level) ? Ui.ACC2 : Ui.TXT);
        t.setPadding(dp(10), dp(4), dp(10), dp(4));
        conBox.addView(t);
    }

    // ---------- панель ----------

    private void build() {
        panel = new FrameLayout(act);
        panel.setBackgroundColor(Ui.SURF);
        panel.setClickable(true);   // касания не проваливаются в страницу под панелью

        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);

        LinearLayout hdr = new LinearLayout(act);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        hdr.setPadding(dp(12), dp(6), dp(6), dp(6));
        TextView title = new TextView(act);
        title.setText("Инспектор");
        title.setTextColor(Ui.TXT);
        title.setTextSize(16);
        title.setTypeface(null, Typeface.BOLD);
        hdr.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        pickBtn = action("Выбрать");
        pickBtn.setOnClickListener(v -> setPick(!picking));
        hdr.addView(pickBtn);
        TextView refresh = action("Обновить");
        refresh.setOnClickListener(v -> refreshTree());
        hdr.addView(refresh);
        TextView close = action("✕");
        close.setOnClickListener(v -> close());
        hdr.addView(close);
        col.addView(hdr);

        LinearLayout tabs = new LinearLayout(act);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setBackgroundColor(Ui.SURF2);
        tabTree = tabBtn("Дерево", 0);
        tabEl = tabBtn("Элемент", 1);
        tabCon = tabBtn("Консоль", 2);
        tabs.addView(tabTree, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tabs.addView(tabEl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tabs.addView(tabCon, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(tabs);

        statusView = new TextView(act);
        statusView.setTextColor(Ui.TXT2);
        statusView.setTextSize(12);
        statusView.setPadding(dp(12), dp(4), dp(12), dp(4));
        col.addView(statusView);

        FrameLayout bodyHolder = new FrameLayout(act);
        treeBox = new LinearLayout(act);
        treeBox.setOrientation(LinearLayout.VERTICAL);
        svTree = new ScrollView(act);
        svTree.addView(treeBox);
        elBox = new LinearLayout(act);
        elBox.setOrientation(LinearLayout.VERTICAL);
        elBox.setPadding(dp(12), dp(8), dp(12), dp(16));
        svEl = new ScrollView(act);
        svEl.addView(elBox);
        conBox = new LinearLayout(act);
        conBox.setOrientation(LinearLayout.VERTICAL);
        svCon = new ScrollView(act);
        svCon.addView(conBox);
        bodyHolder.addView(svTree, MATCH);
        bodyHolder.addView(svEl, MATCH);
        bodyHolder.addView(svCon, MATCH);
        col.addView(bodyHolder, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        panel.addView(col, MATCH);
        showElHint("Выберите элемент в дереве или нажмите «Выбрать» и тапните по элементу страницы.");
    }

    private void showTab(int which) {
        svTree.setVisibility(which == 0 ? View.VISIBLE : View.GONE);
        svEl.setVisibility(which == 1 ? View.VISIBLE : View.GONE);
        svCon.setVisibility(which == 2 ? View.VISIBLE : View.GONE);
        styleTab(tabTree, which == 0);
        styleTab(tabEl, which == 1);
        styleTab(tabCon, which == 2);
        if (which == 2) renderConsole();
    }

    private void styleTab(TextView t, boolean on) {
        t.setTextColor(on ? Ui.ACC : Ui.TXT2);
        t.setTypeface(null, on ? Typeface.BOLD : Typeface.NORMAL);
    }

    private TextView tabBtn(String label, int which) {
        TextView t = new TextView(act);
        t.setText(label);
        t.setTextSize(14);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(4), dp(10), dp(4), dp(10));
        t.setOnClickListener(v -> showTab(which));
        return t;
    }

    private TextView action(String label) {
        TextView t = new TextView(act);
        t.setText(label);
        t.setTextColor(Ui.TXT2);
        t.setTextSize(14);
        t.setPadding(dp(10), dp(8), dp(10), dp(8));
        return t;
    }

    private TextView section(String label) {
        TextView t = new TextView(act);
        t.setText(label);
        t.setTextColor(Ui.ACC2);
        t.setTextSize(12);
        t.setTypeface(null, Typeface.BOLD);
        t.setPadding(0, dp(12), 0, dp(4));
        return t;
    }

    private TextView text(String s, int color, boolean bold) {
        TextView t = mono(s);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        t.setTextIsSelectable(true);
        return t;
    }

    private TextView mono(String s) {
        TextView t = new TextView(act);
        t.setText(s);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextSize(12);
        return t;
    }

    private void setStatus(String s) {
        if (statusView != null) statusView.setText(s);
    }

    private void copy(String what, String text) {
        ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Nimbus " + what, text));
        Toast.makeText(act, what + " скопирован", Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return Math.round(v * act.getResources().getDisplayMetrics().density);
    }

    private static final ViewGroup.LayoutParams MATCH =
            new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
}
