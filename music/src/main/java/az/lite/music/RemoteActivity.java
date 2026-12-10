package az.lite.music;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Kompüterdəki Lite Music-i idarə etmək üçün enli (landscape) ekran:
 * solda saat + indi oxunan mahnı + pleyer, sağda mahnılar / növbə siyahısı.
 * Telefonun öz pleyerinə toxunmur — bütün əmrlər şəbəkə ilə kompüterə gedir.
 */
public class RemoteActivity extends Activity {

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(3);
    private Remote remote;

    private FrameLayout root;
    private TextView clock, date, pcName, status, title, artist, pos, dur;
    private ImageView art, play, shuffle, repeat, volIcon;
    private SeekBar seek, vol;
    private EditText search;
    private TextView tabSongs, tabQueue;
    private ListView list;

    private JSONObject state;
    private final List<JSONObject> tracks = new ArrayList<>();
    private final List<JSONObject> queue = new ArrayList<>();
    private final List<JSONObject> shown = new ArrayList<>();
    private BaseAdapter adapter;
    private boolean showQueue;
    private int libCount = -1;
    private String queueKey = "", artRel = null;
    private boolean seeking, volDragging, polling, connecting;
    private int fails;
    private long lastVolSend;

    private final SimpleDateFormat hm = new SimpleDateFormat("HH:mm", Locale.ROOT);
    private SimpleDateFormat day;

    private final Runnable clockTick = new Runnable() {
        @Override
        public void run() {
            Date d = new Date();
            clock.setText(hm.format(d));
            date.setText(day.format(d));
            ui.postDelayed(this, 1000 - (System.currentTimeMillis() % 1000));
        }
    };

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (!polling) return;
            io.execute(() -> {
                try {
                    JSONObject s = new JSONObject(remote.get("/api/state"));
                    ui.post(() -> apply(s));
                } catch (Remote.HttpError e) {
                    ui.post(() -> onError(e.code));
                } catch (IOException | JSONException e) {
                    ui.post(() -> onError(0));
                }
            });
            ui.postDelayed(this, 1000);
        }
    };

    // ================================================================ lifecycle

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        L.init(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        day = new SimpleDateFormat("EEEE, d MMMM", L.locale());
        remote = new Remote(this);
        build();
        setContentView(root);
        immersive();
    }

    @Override
    protected void onResume() {
        super.onResume();
        immersive();
        ui.post(clockTick);
        if (remote.paired()) startPolling();
        else showConnect();
    }

    @Override
    protected void onPause() {
        super.onPause();
        polling = false;
        ui.removeCallbacks(poll);
        ui.removeCallbacks(clockTick);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        io.shutdownNow();
    }

    @Override
    public void onBackPressed() {
        if (Sheet.closeTop()) return;
        finish();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) immersive();
    }

    @SuppressWarnings("deprecation")
    private void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    // ================================================================ görünüş

    private int dp(float v) { return Ui.dp(this, v); }

    private TextView text(float sp, int color, Typeface tf) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(tf);
        return t;
    }

    private ImageView icon(int res, int sizeDp, int padDp) {
        ImageView v = new ImageView(this);
        v.setImageResource(res);
        v.setPadding(dp(padDp), dp(padDp), dp(padDp), dp(padDp));
        v.setBackground(Ui.pressable(0, Ui.SURFACE3));
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        v.setClickable(true);
        return v;
    }

    private SeekBar bar(int max) {
        SeekBar s = new SeekBar(this);
        s.setMax(max);
        s.setProgressDrawable(getDrawable(R.drawable.seek_progress));
        s.setThumb(getDrawable(R.drawable.seek_thumb));
        s.setSplitTrack(false);
        s.setThumbOffset(0);
        s.setPadding(0, 0, 0, 0);
        return s;
    }

    private void build() {
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF0E0E0E);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.HORIZONTAL);
        content.setPadding(dp(20), dp(14), dp(20), dp(14));
        root.addView(content, new FrameLayout.LayoutParams(-1, -1));

        // ---------------- sol: saat + pleyer
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        content.addView(left, new LinearLayout.LayoutParams(0, -1, 1.1f));

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        ImageView back = icon(R.drawable.i_back, 44, 11);
        back.setOnClickListener(v -> finish());
        top.addView(back);
        LinearLayout clockCol = new LinearLayout(this);
        clockCol.setOrientation(LinearLayout.VERTICAL);
        clockCol.setPadding(dp(8), 0, 0, 0);
        clock = text(44, Ui.TEXT, Ui.BOLD);
        clock.setIncludeFontPadding(false);
        date = text(13, Ui.TEXT2, Ui.MEDIUM);
        clockCol.addView(clock);
        clockCol.addView(date);
        top.addView(clockCol, new LinearLayout.LayoutParams(0, -2, 1f));
        LinearLayout pcCol = new LinearLayout(this);
        pcCol.setOrientation(LinearLayout.VERTICAL);
        pcCol.setGravity(Gravity.END);
        pcCol.setPadding(dp(10), dp(6), dp(10), dp(6));
        pcCol.setBackground(Ui.pressable(0, Ui.SURFACE3));
        pcCol.setClickable(true);
        pcName = text(14, Ui.TEXT, Ui.BOLD);
        pcName.setSingleLine(true);
        pcName.setEllipsize(TextUtils.TruncateAt.END);
        pcName.setMaxWidth(dp(200));
        status = text(12, Ui.TEXT2, Ui.MEDIUM);
        pcCol.addView(pcName);
        pcCol.addView(status);
        pcCol.setOnClickListener(v -> pcMenu());
        top.addView(pcCol);
        left.addView(top);

        // şəkil + ad
        LinearLayout now = new LinearLayout(this);
        now.setGravity(Gravity.CENTER_VERTICAL);
        now.setPadding(0, dp(16), 0, 0);
        art = new ImageView(this);
        art.setScaleType(ImageView.ScaleType.CENTER_CROP);
        art.setBackgroundColor(Ui.SURFACE3);
        art.setImageResource(R.drawable.i_note);
        art.setPadding(dp(30), dp(30), dp(30), dp(30));
        now.addView(art, new LinearLayout.LayoutParams(dp(132), dp(132)));
        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setPadding(dp(16), 0, 0, 0);
        title = text(22, Ui.TEXT, Ui.BOLD);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        artist = text(15, Ui.TEXT2, Ui.MEDIUM);
        artist.setSingleLine(true);
        artist.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(title);
        info.addView(artist);
        now.addView(info, new LinearLayout.LayoutParams(0, -2, 1f));
        left.addView(now);

        // irəliləmə
        seek = bar(1000);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, dp(32));
        slp.topMargin = dp(14);
        left.addView(seek, slp);
        LinearLayout times = new LinearLayout(this);
        pos = text(12, Ui.TEXT2, Ui.MEDIUM);
        dur = text(12, Ui.TEXT2, Ui.MEDIUM);
        dur.setGravity(Gravity.END);
        times.addView(pos, new LinearLayout.LayoutParams(0, -2, 1f));
        times.addView(dur, new LinearLayout.LayoutParams(0, -2, 1f));
        left.addView(times);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                if (user && state != null) pos.setText(Song.time((long) (p / 1000.0 * state.optDouble("dur", 0) * 1000)));
            }
            @Override public void onStartTrackingTouch(SeekBar s) { seeking = true; }
            @Override public void onStopTrackingTouch(SeekBar s) {
                seeking = false;
                if (state == null) return;
                double v = s.getProgress() / 1000.0 * state.optDouble("dur", 0);
                send(obj("seek").put2("v", v));
            }
        });

        // idarə düymələri
        LinearLayout ctl = new LinearLayout(this);
        ctl.setGravity(Gravity.CENTER);
        ctl.setPadding(0, dp(6), 0, 0);
        shuffle = icon(R.drawable.i_shuffle, 52, 14);
        ImageView prev = icon(R.drawable.i_prev, 56, 14);
        play = icon(R.drawable.i_play, 64, 16);
        play.setBackground(Ui.pressable(Ui.ACCENT, 0xFFE0BC00));
        play.setColorFilter(Ui.ON_ACCENT);
        ImageView next = icon(R.drawable.i_next, 56, 14);
        repeat = icon(R.drawable.i_repeat, 52, 14);
        for (View v : new View[]{shuffle, prev, play, next, repeat}) {
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) v.getLayoutParams();
            lp.leftMargin = dp(8);
            lp.rightMargin = dp(8);
            ctl.addView(v, lp);
        }
        shuffle.setOnClickListener(v -> send(obj("shuffle")));
        prev.setOnClickListener(v -> send(obj("prev")));
        play.setOnClickListener(v -> send(obj("toggle")));
        next.setOnClickListener(v -> send(obj("next")));
        repeat.setOnClickListener(v -> send(obj("repeat")));
        left.addView(ctl);

        // səs
        LinearLayout volRow = new LinearLayout(this);
        volRow.setGravity(Gravity.CENTER_VERTICAL);
        volRow.setPadding(dp(40), dp(10), dp(40), 0);
        volIcon = icon(R.drawable.i_volume, 40, 10);
        volIcon.setOnClickListener(v -> send(obj("mute")));
        volRow.addView(volIcon);
        vol = bar(100);
        volRow.addView(vol, new LinearLayout.LayoutParams(0, dp(32), 1f));
        vol.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                // sürüşdürərkən çox sorğu göndərmə
                if (user && System.currentTimeMillis() - lastVolSend > 150) {
                    lastVolSend = System.currentTimeMillis();
                    send(obj("vol").put2("v", p / 100.0));
                }
            }
            @Override public void onStartTrackingTouch(SeekBar s) { volDragging = true; }
            @Override public void onStopTrackingTouch(SeekBar s) {
                volDragging = false;
                send(obj("vol").put2("v", s.getProgress() / 100.0));
            }
        });
        left.addView(volRow);

        // ---------------- sağ: siyahı
        View gap = new View(this);
        content.addView(gap, new LinearLayout.LayoutParams(dp(22), 1));
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        content.addView(right, new LinearLayout.LayoutParams(0, -1, 1f));

        LinearLayout tabs = new LinearLayout(this);
        tabSongs = tab(L.t("Mahnılar"));
        tabQueue = tab(L.t("Növbə"));
        tabs.addView(tabSongs);
        tabs.addView(tabQueue);
        tabSongs.setOnClickListener(v -> setTab(false));
        tabQueue.setOnClickListener(v -> setTab(true));
        right.addView(tabs);

        search = Ui.input(this, "Mahnı, ifaçı, albom axtar…");
        search.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(-1, -2);
        sl.topMargin = dp(10);
        sl.bottomMargin = dp(8);
        right.addView(search, sl);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) { filter(); }
        });

        list = new ListView(this);
        list.setDivider(null);
        list.setSelector(android.R.color.transparent);
        list.setFastScrollEnabled(true);
        adapter = new BaseAdapter() {
            @Override public int getCount() { return shown.size(); }
            @Override public Object getItem(int i) { return shown.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i, View cv, ViewGroup parent) { return row(i, cv); }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, i, id) -> onPick(i));
        right.addView(list, new LinearLayout.LayoutParams(-1, 0, 1f));

        paintTabs();
        showTrack(null);
        status.setText(L.t("Qoşulur…"));
        pcName.setText(remote.name != null ? remote.name : L.t("Kompüter"));
    }

    private TextView tab(String s) {
        TextView t = text(14, Ui.TEXT, Ui.BOLD);
        t.setText(s.toUpperCase(L.locale()));
        t.setLetterSpacing(0.05f);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(16), dp(10), dp(16), dp(10));
        t.setClickable(true);
        return t;
    }

    private void setTab(boolean q) {
        showQueue = q;
        queueKey = "";
        paintTabs();
        filter();
        if (q) refreshQueue();
    }

    private void paintTabs() {
        tabSongs.setBackground(Ui.pressable(showQueue ? Ui.SURFACE2 : Ui.ACCENT, Ui.SURFACE3));
        tabSongs.setTextColor(showQueue ? Ui.TEXT : Ui.ON_ACCENT);
        tabQueue.setBackground(Ui.pressable(showQueue ? Ui.ACCENT : Ui.SURFACE2, Ui.SURFACE3));
        tabQueue.setTextColor(showQueue ? Ui.ON_ACCENT : Ui.TEXT);
    }

    private static final class Holder {
        TextView title, sub, time;
    }

    private View row(int i, View cv) {
        Holder h;
        if (cv == null) {
            LinearLayout r = new LinearLayout(this);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(dp(12), dp(8), dp(12), dp(8));
            r.setMinimumHeight(dp(56));
            r.setBackground(Ui.pressable(0, Ui.SURFACE3));
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            h = new Holder();
            h.title = text(15, Ui.TEXT, Ui.MEDIUM);
            h.title.setSingleLine(true);
            h.title.setEllipsize(TextUtils.TruncateAt.END);
            h.sub = text(12.5f, Ui.TEXT2, Ui.MEDIUM);
            h.sub.setSingleLine(true);
            h.sub.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(h.title);
            col.addView(h.sub);
            r.addView(col, new LinearLayout.LayoutParams(0, -2, 1f));
            h.time = text(12.5f, Ui.TEXT2, Ui.MEDIUM);
            h.time.setPadding(dp(10), 0, 0, 0);
            r.addView(h.time);
            r.setTag(h);
            cv = r;
        } else {
            h = (Holder) cv.getTag();
        }
        JSONObject t = shown.get(i);
        String cur = state != null && state.optJSONObject("track") != null ? state.optJSONObject("track").optString("r") : null;
        boolean isCur = showQueue ? (state != null && i == state.optInt("qpos", -1) && TextUtils.isEmpty(search.getText()))
                : t.optString("r").equals(cur);
        h.title.setText(t.optString("t"));
        h.title.setTextColor(isCur ? Ui.ACCENT : Ui.TEXT);
        String a = t.optString("a"), al = t.optString("al");
        h.sub.setText(a.isEmpty() ? L.t("Naməlum ifaçı") : al.isEmpty() ? a : a + " · " + al);
        long d = (long) t.optDouble("d", 0);
        h.time.setText(d > 0 ? Song.time(d * 1000) : "");
        return cv;
    }

    // ================================================================ məlumat

    private void startPolling() {
        if (polling) return;
        polling = true;
        fails = 0;
        pcName.setText(remote.name != null ? remote.name : remote.host);
        ui.removeCallbacks(poll);
        ui.post(poll);
    }

    private void onError(int code) {
        if (!polling) return;
        if (code == 401) {
            // Kompüterdə "telefonları ayır" basılıb və ya açar köhnəlib
            polling = false;
            remote.forget();
            Ui.toast(root, L.t("Yenidən qoşulmaq lazımdır"));
            showConnect();
            return;
        }
        fails++;
        if (fails >= 2) {
            status.setText(L.t("Bağlantı yoxdur — kompüterdə Lite Music açıqdır?"));
            status.setTextColor(Ui.DANGER);
        }
    }

    private void apply(JSONObject s) {
        if (!polling) return;
        fails = 0;
        state = s;
        status.setTextColor(Ui.TEXT2);
        status.setText(s.optBoolean("loading") ? L.t("Hazırlanır…") : s.optBoolean("playing") ? L.t("Oxunur") : L.t("Pauza"));
        pcName.setText(s.optString("name", remote.name));

        JSONObject t = s.optJSONObject("track");
        showTrack(t);
        boolean live = s.optBoolean("live");
        double d = s.optDouble("dur", 0), p = s.optDouble("pos", 0);
        if (!seeking) {
            seek.setProgress(d > 0 ? (int) (p / d * 1000) : 0);
            pos.setText(live ? L.t("CANLI") : Song.time((long) (p * 1000)));
        }
        seek.setEnabled(!live && d > 0);
        dur.setText(d > 0 ? Song.time((long) (d * 1000)) : "");
        play.setImageResource(s.optBoolean("playing") ? R.drawable.i_pause : R.drawable.i_play);
        shuffle.setColorFilter(s.optBoolean("shuffle") ? Ui.ACCENT : Ui.TEXT2);
        int rep = s.optInt("repeat", 0);
        repeat.setImageResource(rep == 2 ? R.drawable.i_repeat_one : R.drawable.i_repeat);
        repeat.setColorFilter(rep == 0 ? Ui.TEXT2 : Ui.ACCENT);
        boolean muted = s.optBoolean("muted");
        volIcon.setColorFilter(muted ? Ui.DANGER : Ui.TEXT2);
        if (!volDragging) vol.setProgress(muted ? 0 : (int) Math.round(s.optDouble("vol", 0) * 100));

        int lib = s.optInt("lib", 0);
        if (lib != libCount) {
            libCount = lib;
            refreshTracks();
        }
        String qk = s.optInt("qpos") + "/" + s.optInt("qlen") + "/" + (t != null ? t.optString("r") : "");
        if (showQueue && !qk.equals(queueKey)) {
            queueKey = qk;
            refreshQueue();
        } else {
            adapter.notifyDataSetChanged();
        }
    }

    private void showTrack(JSONObject t) {
        if (t == null) {
            title.setText(L.t("Mahnı seçilməyib"));
            artist.setText("");
            setArt(null);
            artRel = null;
            return;
        }
        title.setText(t.optString("t"));
        String a = t.optString("a");
        artist.setText(a.isEmpty() ? L.t("Naməlum ifaçı") : a);
        String rel = t.optString("r");
        if (!rel.equals(artRel)) {
            artRel = rel;
            setArt(null);
            io.execute(() -> {
                Bitmap bm = null;
                try {
                    byte[] b = remote.bytes("/api/art?s=320&r=" + URLEncoder.encode(rel, StandardCharsets.UTF_8.name()));
                    bm = BitmapFactory.decodeByteArray(b, 0, b.length);
                } catch (IOException ignored) {
                }
                Bitmap fin = bm;
                ui.post(() -> { if (rel.equals(artRel)) setArt(fin); });
            });
        }
    }

    private void setArt(Bitmap bm) {
        if (bm == null) {
            art.setImageResource(R.drawable.i_note);
            art.setPadding(dp(30), dp(30), dp(30), dp(30));
            art.setColorFilter(Ui.TEXT2);
        } else {
            art.clearColorFilter();
            art.setPadding(0, 0, 0, 0);
            art.setImageBitmap(bm);
        }
    }

    private void refreshTracks() {
        io.execute(() -> {
            try {
                JSONArray a = new JSONArray(remote.get("/api/tracks"));
                List<JSONObject> l = new ArrayList<>(a.length());
                for (int i = 0; i < a.length(); i++) l.add(a.getJSONObject(i));
                ui.post(() -> {
                    tracks.clear();
                    tracks.addAll(l);
                    filter();
                });
            } catch (IOException | JSONException ignored) {
            }
        });
    }

    private void refreshQueue() {
        io.execute(() -> {
            try {
                JSONArray a = new JSONArray(remote.get("/api/queue"));
                List<JSONObject> l = new ArrayList<>(a.length());
                for (int i = 0; i < a.length(); i++) l.add(a.getJSONObject(i));
                ui.post(() -> {
                    queue.clear();
                    queue.addAll(l);
                    filter();
                    if (state != null && TextUtils.isEmpty(search.getText())) {
                        list.setSelectionFromTop(Math.max(0, state.optInt("qpos") - 2), 0);
                    }
                });
            } catch (IOException | JSONException ignored) {
            }
        });
    }

    private void filter() {
        String q = search.getText().toString().trim().toLowerCase(L.locale());
        shown.clear();
        for (JSONObject t : showQueue ? queue : tracks) {
            if (q.isEmpty() || (t.optString("t") + " " + t.optString("a") + " " + t.optString("al")).toLowerCase(L.locale()).contains(q)) {
                shown.add(t);
            }
        }
        adapter.notifyDataSetChanged();
    }

    private void onPick(int i) {
        if (i < 0 || i >= shown.size()) return;
        if (showQueue) {
            int qi = queue.indexOf(shown.get(i));
            if (qi >= 0) send(obj("jump").put2("i", qi));
            return;
        }
        JSONArray rels = new JSONArray();
        for (JSONObject t : shown) rels.put(t.optString("r"));
        send(obj("play").put2("rels", rels).put2("i", i));
    }

    // ================================================================ əmrlər

    /** Kiçik köməkçi: zəncirvari JSON. */
    private static final class Obj extends JSONObject {
        Obj put2(String k, Object v) {
            try { put(k, v); } catch (JSONException ignored) { }
            return this;
        }
    }

    private static Obj obj(String c) {
        return new Obj().put2("c", c);
    }

    private void send(JSONObject cmd) {
        if (!remote.paired()) return;
        String body = cmd.toString();
        io.execute(() -> {
            try {
                remote.cmd(body);
                ui.post(() -> ui.post(poll)); // dərhal yenilə
            } catch (Remote.HttpError e) {
                ui.post(() -> onError(e.code));
            } catch (IOException e) {
                ui.post(() -> Ui.toast(root, L.t("Kompüterə çatmadı")));
            }
        });
    }

    // ================================================================ qoşulma

    private void pcMenu() {
        Sheet.menu(root, remote.name != null ? remote.name : L.t("Kompüter"),
                new String[]{L.t("Başqa kompüter seç"), L.t("!Ayır")}, i -> {
                    polling = false;
                    if (i == 1) {
                        remote.forget();
                        finish();
                    } else {
                        showConnect();
                    }
                });
    }

    private void showConnect() {
        if (connecting) return;
        connecting = true;
        status.setText(L.t("Qoşulmayıb"));
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        TextView hint = text(14, Ui.TEXT2, Ui.MEDIUM);
        hint.setText(L.t("Kompüterdə Lite Music → Ayarlar → Telefondan idarə → Açıq. Telefon və kompüter eyni Wi-Fi-da olmalıdır."));
        hint.setPadding(0, 0, 0, dp(10));
        box.addView(hint);
        TextView scanning = text(14, Ui.ACCENT, Ui.MEDIUM);
        scanning.setText(L.t("Axtarılır…"));
        box.addView(scanning);
        LinearLayout found = new LinearLayout(this);
        found.setOrientation(LinearLayout.VERTICAL);
        box.addView(found);

        Sheet sh = new Sheet(root, L.t("Kompüterə qoşul"));
        sh.add(box)
                .button(L.t("IP ilə"), false, this::manualIp)
                .button(L.t("Yenidən axtar"), false, () -> { connecting = false; showConnect(); })
                .onDismiss(() -> {
                    connecting = false;
                    // Düymə başqa pəncərə açırsa (IP, kod) çıxma; sadəcə bağlanıbsa ekrandan çıx
                    ui.post(() -> { if (!remote.paired() && !Sheet.anyOpen() && !connecting) finish(); });
                })
                .show();
        io.execute(() -> {
            List<Remote.Pc> pcs = Remote.discover(2500);
            ui.post(() -> {
                scanning.setText(pcs.isEmpty() ? L.t("Kompüter tapılmadı. IP ilə qoşulmağı yoxla.") : L.t("Tapıldı:"));
                scanning.setTextColor(pcs.isEmpty() ? Ui.TEXT2 : Ui.ACCENT);
                for (Remote.Pc pc : pcs) {
                    TextView r = Ui.row(this, pc.name + "   ·   " + pc.host);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                    lp.topMargin = dp(6);
                    found.addView(r, lp);
                    r.setOnClickListener(v -> {
                        sh.onDismiss(null);
                        sh.dismiss();
                        connecting = false;
                        askPin(pc);
                    });
                }
            });
        });
    }

    private void manualIp() {
        connecting = false;
        EditText in = Ui.input(this, "192.168.1.10");
        in.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        if (remote.host != null) in.setText(remote.host);
        new Sheet(root, L.t("Kompüterin IP ünvanı")).add(in)
                .button(L.t("Ləğv et"), false, () -> { if (!remote.paired()) finish(); })
                .button(L.t("Davam"), true, () -> {
                    String h = in.getText().toString().trim();
                    int port = Remote.HTTP_PORT;
                    int c = h.lastIndexOf(':');
                    if (c > 0) {
                        try { port = Integer.parseInt(h.substring(c + 1)); } catch (NumberFormatException ignored) { }
                        h = h.substring(0, c);
                    }
                    if (!h.isEmpty()) askPin(new Remote.Pc(h, h, port));
                })
                .show();
    }

    private void askPin(Remote.Pc pc) {
        EditText in = Ui.input(this, L.t("6 rəqəmli kod"));
        in.setInputType(InputType.TYPE_CLASS_NUMBER);
        TextView hint = text(13, Ui.TEXT2, Ui.MEDIUM);
        hint.setText(L.t("Kodu kompüterdə Ayarlar → Telefondan idarə bölməsində görəcəksən."));
        hint.setPadding(0, dp(8), 0, 0);
        new Sheet(root, pc.name).add(in).add(hint)
                .button(L.t("Ləğv et"), false, () -> { if (!remote.paired()) finish(); })
                .button(L.t("Qoşul"), true, () -> {
                    String pin = in.getText().toString();
                    io.execute(() -> {
                        try {
                            remote.pair(pc, pin);
                            ui.post(() -> {
                                Ui.toast(root, L.t("Qoşuldu"));
                                libCount = -1;
                                startPolling();
                            });
                        } catch (Remote.HttpError e) {
                            ui.post(() -> {
                                Ui.toast(root, e.code == 401 ? L.t("Kod səhvdir") : e.code == 429 ? L.t("Çox cəhd — bir dəqiqə gözlə") : L.t("Kompüterə çatmadı"));
                                askPin(pc);
                            });
                        } catch (IOException e) {
                            ui.post(() -> {
                                Ui.toast(root, L.t("Kompüterə çatmadı"));
                                askPin(pc);
                            });
                        }
                    });
                })
                .show();
        in.requestFocus();
    }
}
