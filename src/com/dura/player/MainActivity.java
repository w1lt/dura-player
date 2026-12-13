package com.dura.player;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Single-activity, D-pad-first music player for a 240x320 non-touch phone.
 * Every screen is a plain list (or the Now Playing page) with a bright focus highlight and a softkey bar.
 */
public class MainActivity extends Activity implements PlaybackService.Listener {
    // ---- palette: high contrast for a small TFT ----
    static final int BG = Color.rgb(34, 36, 38);        // charcoal
    static final int BAR = Color.rgb(52, 55, 58);       // title + softkey bars
    static final int FG = Color.rgb(222, 224, 226);     // main text
    static final int DIM = Color.rgb(150, 154, 158);    // secondary text
    static final int HI = Color.rgb(176, 188, 198);     // focus background: muted steel grey-blue
    static final int HI_TEXT = Color.rgb(24, 26, 28);
    static final int HI_DIM = Color.rgb(70, 74, 78);    // selected row while list is not focused

    private float density;
    private TextView titleBar, skL, skC, skR;
    private LinearLayout softBar;          // in-app softkey bar (hidden when the phone's own bar is usable)
    private KSoftkeys ks;                  // Kyocera system softkey bar, if present
    private long lastSoftkeyMs;
    private FrameLayout content;
    private final ArrayDeque<Screen> stack = new ArrayDeque<>();
    private Screen cur;
    private MenuScreen menu;
    private List<Song> songs = new ArrayList<>();
    private PlaybackService svc;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean loading = true;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName n, IBinder b) {
            svc = ((PlaybackService.LocalBinder) b).get();
            svc.setListener(MainActivity.this);
            onChanged();
            tryRestore();
        }

        @Override
        public void onServiceDisconnected(ComponentName n) {
            svc = null;
        }
    };

    // ================= lifecycle =================

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        // Size everything in real pixels relative to a 240px-wide screen (this phone reports a tiny density, so dp/sp came out too small).
        density = Math.max(0.5f, getResources().getDisplayMetrics().widthPixels / 240f);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        buildChrome();
        ks = KSoftkeys.create(getWindow(), new java.util.function.IntConsumer() {
            public void accept(int index) {
                onSystemSoftkey(index);
            }
        });
        if (ks != null) {
            softBar.setVisibility(View.GONE);   // use the phone's own bottom bar instead of ours
            // the see-through softkey bar lets the window run under the status bar and bottom bar: keep content clear of both
            int sbId = getResources().getIdentifier("status_bar_height", "dimen", "android");
            ((View) content.getParent()).setPadding(0, sbId > 0 ? getResources().getDimensionPixelSize(sbId) : dp(24), 0, dp(26));
        }
        bindService(new Intent(this, PlaybackService.class), conn, Context.BIND_AUTO_CREATE);
        menu = new MenuScreen();
        setScreen(menu);
        if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
            reload();
            // quietly pick up newly synced songs, then refresh the list (replaces the old manual "Rescan" item)
            Library.rescan(this, new Runnable() {
                public void run() {
                    reload();
                }
            });
        } else {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, 1);
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
            reload();
        } else {
            loading = false;
            toast("Storage permission is needed to find your music");
        }
    }

    @Override
    protected void onDestroy() {
        if (svc != null) svc.setListener(null);
        unbindService(conn);
        super.onDestroy();
    }

    private void reload() {
        loading = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<Song> l = Library.load(MainActivity.this);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        songs = l;
                        loading = false;
                        if (cur == menu) menu.refresh();
                        tryRestore();
                    }
                });
            }
        }).start();
    }

    private boolean restoreTried;

    /** Once the library and the player are both ready, pick up where the last session left off (paused). */
    private void tryRestore() {
        if (restoreTried || svc == null || loading) return;
        restoreTried = true;
        if (svc.restore(songs)) {
            if (cur == menu && stack.isEmpty()) push(new NowPlayingScreen());
            else onChanged();
        }
    }

    @Override
    public void onChanged() {
        if (cur instanceof NowPlayingScreen) ((NowPlayingScreen) cur).refresh();
    }

    // ================= chrome (title bar, content, softkey bar) =================

    /** "dp" here = design pixels: 1 unit = 1 real pixel on a 240px-wide screen. */
    private int dp(int v) {
        return (int) (v * density + 0.5f);
    }

    /** text size in design pixels (see dp) */
    private void ts(TextView t, float v) {
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, v * density);
    }

    private void buildChrome() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        titleBar = new TextView(this);
        titleBar.setTextColor(HI);
        ts(titleBar, 15);
        titleBar.setTypeface(Typeface.DEFAULT_BOLD);
        titleBar.setBackgroundColor(BAR);
        titleBar.setSingleLine(true);
        titleBar.setEllipsize(TextUtils.TruncateAt.END);
        titleBar.setGravity(Gravity.CENTER_VERTICAL);
        titleBar.setPadding(dp(8), 0, dp(8), 0);
        root.addView(titleBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(26)));

        content = new FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout bar = new LinearLayout(this);
        softBar = bar;
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(BAR);
        skL = softkey(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        skC = softkey(Gravity.CENTER);
        skR = softkey(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        skL.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                cur.leftAction();
            }
        });
        skC.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                cur.centerAction();
            }
        });
        skR.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                cur.rightAction();
            }
        });
        bar.addView(skL, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        bar.addView(skC, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        bar.addView(skR, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(28)));
        setContentView(root);
    }

    private TextView softkey(int gravity) {
        TextView t = new TextView(this);
        ts(t, 14);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(gravity);
        t.setSingleLine(true);
        t.setPadding(dp(6), 0, dp(6), 0);
        t.setFocusable(true);
        t.setClickable(true);
        StateListDrawable sl = new StateListDrawable();
        sl.addState(new int[]{android.R.attr.state_focused}, new ColorDrawable(HI));
        sl.addState(new int[]{}, new ColorDrawable(BAR));
        t.setBackground(sl);
        t.setTextColor(new ColorStateList(new int[][]{{android.R.attr.state_focused}, {}}, new int[]{HI_TEXT, FG}));
        return t;
    }

    void updateSoftkeys() {
        skL.setText(cur.lbl[0]);
        skC.setText(cur.lbl[1]);
        skR.setText(cur.lbl[2]);
        if (ks != null) {
            ks.apply(cur.lbl[0], cur.lbl[1], cur.lbl[2]);
            // the on-screen keyboard (Search) resets the system bar when it opens: set the labels again shortly after
            ui.removeCallbacks(reapplyKeys);
            ui.postDelayed(reapplyKeys, 450);
            ui.postDelayed(reapplyKeys, 1200);
        }
    }

    private final Runnable reapplyKeys = new Runnable() {
        public void run() {
            if (ks != null && cur != null) ks.apply(cur.lbl[0], cur.lbl[1], cur.lbl[2]);
        }
    };

    @Override
    protected void onResume() {
        super.onResume();
        if (cur != null) updateSoftkeys();   // the system bar can reset while we were away
    }

    /**
     * Kyocera phones draw their own softkey strip at the bottom. Their framework class
     * jp.kyocera.kcfp.util.KCfpSoftkeyGuide lets an app set the three labels and hear presses.
     * Everything is reflection, so on any other phone this quietly stays null and the in-app bar is used.
     */
    static final class KSoftkeys {
        Object guide;
        java.lang.reflect.Method setText, setEnabled, show, invalidate, translucent;
        int sk1, csk, sk2;

        static KSoftkeys create(android.view.Window w, final java.util.function.IntConsumer onPress) {
            try {
                Class<?> c = Class.forName("jp.kyocera.kcfp.util.KCfpSoftkeyGuide");
                KSoftkeys k = new KSoftkeys();
                k.guide = c.getMethod("getSoftkeyGuide", android.view.Window.class).invoke(null, w);
                if (k.guide == null) return null;
                k.setText = c.getMethod("setText", int.class, CharSequence.class);
                k.setEnabled = c.getMethod("setEnabled", int.class, boolean.class);
                k.show = c.getMethod("show");
                try {
                    k.translucent = c.getMethod("translucent", boolean.class);
                } catch (Throwable ignored) {
                }
                try {
                    k.invalidate = c.getMethod("invalidate");
                } catch (Throwable ignored) {
                }
                k.sk1 = c.getField("INDEX_SK1").getInt(null);
                k.csk = c.getField("INDEX_CSK").getInt(null);
                k.sk2 = c.getField("INDEX_SK2").getInt(null);
                final Class<?> li = Class.forName("jp.kyocera.kcfp.util.KCfpSoftkeyGuide$SoftkeyEventListener");
                Object proxy = java.lang.reflect.Proxy.newProxyInstance(li.getClassLoader(), new Class<?>[]{li},
                        new java.lang.reflect.InvocationHandler() {
                            public Object invoke(Object p, java.lang.reflect.Method m, Object[] a) {
                                if ("onSoftkeySelected".equals(m.getName()) && a != null && a.length == 1) {
                                    onPress.accept((Integer) a[0]);
                                }
                                return null;
                            }
                        });
                java.lang.reflect.Method sl = c.getMethod("setSoftkeyEventListener", int.class, li);
                sl.invoke(k.guide, k.sk1, proxy);
                sl.invoke(k.guide, k.csk, proxy);
                sl.invoke(k.guide, k.sk2, proxy);
                return k;
            } catch (Throwable t) {
                return null;
            }
        }

        void set(int idx, String text) {
            try {
                setText.invoke(guide, idx, text == null ? "" : text);
                setEnabled.invoke(guide, idx, text != null && text.length() > 0);
            } catch (Throwable ignored) {
            }
        }

        void apply(String l, String c, String r) {
            set(sk1, l);
            set(csk, c);
            set(sk2, r);
            try {
                if (translucent != null) translucent.invoke(guide, true);   // let our dark background show through the white bar
                if (invalidate != null) invalidate.invoke(guide);
                show.invoke(guide);
            } catch (Throwable ignored) {
            }
        }
    }

    /** Called when the phone's own softkey strip reports a press. The same press may also arrive as a key event, so debounce. */
    private void onSystemSoftkey(final int index) {
        ui.post(new Runnable() {
            public void run() {
                android.util.Log.i("DURAKEY", "system softkey index=" + index);
                long now = android.os.SystemClock.uptimeMillis();
                if (now - lastSoftkeyMs < 350 || cur == null || ks == null) return;
                if (index == ks.sk1) {
                    lastSoftkeyMs = now;
                    cur.leftAction();
                } else if (index == ks.sk2) {
                    lastSoftkeyMs = now;
                    cur.rightAction();
                } else if (index == ks.csk) {
                    // the system swallows the OK / centre key and reports it here instead of as DPAD_CENTER
                    lastSoftkeyMs = now;
                    cur.centerAction();
                }
            }
        });
    }

    private void setScreen(Screen s) {
        cur = s;
        content.removeAllViews();
        content.addView(s.view(), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        titleBar.setText(s.title);
        updateSoftkeys();
        s.onShow();
        View f = s.focusTarget();
        if (f != null) f.requestFocus();
    }

    void push(Screen s) {
        if (cur != null) {
            cur.onHide();
            stack.push(cur);
        }
        setScreen(s);
    }

    void back() {
        if (stack.isEmpty()) {
            moveTaskToBack(true); // keep playing in the background
            return;
        }
        cur.onHide();
        setScreen(stack.pop());
    }

    void goHome() {
        if (cur == menu) return;
        cur.onHide();
        stack.clear();
        setScreen(menu);
    }

    void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    // ================= keys =================

    @Override
    public boolean dispatchKeyEvent(KeyEvent ev) {
        if (ev.getAction() == KeyEvent.ACTION_DOWN && cur != null) {
            int c = ev.getKeyCode();
            android.util.Log.i("DURAKEY", "key " + c + " " + KeyEvent.keyCodeToString(c));
            View f = getCurrentFocus();
            boolean typing = f instanceof EditText;
            if (cur.onKey(c, ev, typing)) return true;
            switch (c) {
                case KeyEvent.KEYCODE_SOFT_LEFT:
                case KeyEvent.KEYCODE_MENU:
                    cur.leftAction();
                    return true;
                case KeyEvent.KEYCODE_SOFT_RIGHT:
                    cur.rightAction();
                    return true;
                case KeyEvent.KEYCODE_DEL:
                    if (!typing || ((EditText) f).length() == 0) {
                        cur.backAction();
                        return true;
                    }
                    break;
                case KeyEvent.KEYCODE_0:
                    if (!typing) {
                        goHome();
                        menu.focusSearch();
                        return true;
                    }
                    break;
                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                case KeyEvent.KEYCODE_HEADSETHOOK:
                    if (svc != null) svc.togglePlay();
                    return true;
                case KeyEvent.KEYCODE_MEDIA_NEXT:
                    if (svc != null) svc.next();
                    return true;
                case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                    if (svc != null) svc.prev();
                    return true;
                default:
                    break;
            }
        }
        return super.dispatchKeyEvent(ev);
    }

    @Override
    public void onBackPressed() {
        if (cur != null) cur.backAction();
    }

    // ================= building blocks =================

    abstract class Screen {
        String title = "";
        String[] lbl = {"Menu", "OK", "Back"};

        abstract View view();

        void onShow() {
        }

        void onHide() {
        }

        View focusTarget() {
            return null;
        }

        boolean onKey(int code, KeyEvent e, boolean typing) {
            return false;
        }

        void leftAction() {
            goHome();
        }

        void centerAction() {
        }

        void rightAction() {
            back();
        }

        /** The phone's dedicated CLR / Back key. Usually the same as the right softkey, but Now Playing uses that for shuffle. */
        void backAction() {
            rightAction();
        }
    }

    static final class Row {
        final String text;
        final String sub;
        final Runnable action;
        String artPath;   // if set, the row shows this song file's embedded cover as a thumbnail

        Row(String text, String sub, Runnable action) {
            this.text = text;
            this.sub = sub;
            this.action = action;
        }

        Row art(String path) {
            artPath = path;
            return this;
        }
    }

    /** One list row: big text + optional small second line; inverted colours when selected. */
    private final class RowView extends LinearLayout {
        final ImageView img;
        final TextView t, s;
        String shownArt;

        RowView(Context c) {
            super(c);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(8), dp(3), dp(8), dp(3));
            img = new ImageView(c);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setBackgroundColor(Color.rgb(60, 63, 66));
            LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(46), dp(46));
            ip.rightMargin = dp(8);
            addView(img, ip);
            LinearLayout col = new LinearLayout(c);
            col.setOrientation(VERTICAL);
            t = new TextView(c);
            ts(t, 18);
            t.setSingleLine(true);
            t.setEllipsize(TextUtils.TruncateAt.END);
            s = new TextView(c);
            ts(s, 13);
            s.setSingleLine(true);
            s.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(t);
            col.addView(s);
            addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }

        /** state: 0 normal, 1 selected+focused, 2 selected but list not focused */
        int lastState = -1;

        void bind(Row r, int state) {
            t.setText(r.text);
            s.setText(r.sub);
            if ((state == 1) != (lastState == 1)) {
                // the highlighted row scrolls its title sideways when it's too long; others truncate with "..."
                if (state == 1) {
                    t.setEllipsize(TextUtils.TruncateAt.MARQUEE);
                    t.setMarqueeRepeatLimit(-1);
                    t.setSelected(true);
                } else {
                    t.setSelected(false);
                    t.setEllipsize(TextUtils.TruncateAt.END);
                }
            }
            lastState = state;
            s.setVisibility(r.sub == null || r.sub.length() == 0 ? GONE : VISIBLE);
            if (r.artPath == null) {
                img.setVisibility(GONE);
                shownArt = null;
            } else {
                img.setVisibility(VISIBLE);
                if (!r.artPath.equals(shownArt)) {
                    shownArt = r.artPath;
                    img.setImageBitmap(null);
                    final String want = r.artPath;
                    Art.loadThumb(want, dp(46), new Art.Callback() {
                        public void got(Bitmap b) {
                            if (want.equals(shownArt)) img.setImageBitmap(b);
                        }
                    });
                }
            }
            if (state == 1) {
                setBackgroundColor(HI);
                t.setTextColor(HI_TEXT);
                s.setTextColor(Color.rgb(64, 70, 76));
            } else if (state == 2) {
                setBackgroundColor(HI_DIM);
                t.setTextColor(FG);
                s.setTextColor(DIM);
            } else {
                setBackgroundColor(Color.TRANSPARENT);
                t.setTextColor(FG);
                s.setTextColor(DIM);
            }
        }
    }

    /** A ListView of rows with D-pad selection highlight. */
    final class RowList {
        final ListView lv;
        final List<Row> rows = new ArrayList<>();
        int sel = 0;
        int hdr = 0;
        int hdrHeight = 0;

        RowList(Context c) {
            lv = new ListView(c);
            lv.setId(View.generateViewId());
            lv.setBackgroundColor(BG);
            lv.setDivider(null);
            lv.setSelector(new ColorDrawable(Color.TRANSPARENT));
            lv.setFocusable(true);
            lv.setAdapter(new BaseAdapter() {
                public int getCount() {
                    return rows.size();
                }

                public Object getItem(int i) {
                    return rows.get(i);
                }

                public long getItemId(int i) {
                    return i;
                }

                public View getView(int i, View v, ViewGroup p) {
                    RowView rv = v instanceof RowView ? (RowView) v : new RowView(p.getContext());
                    rv.bind(rows.get(i), stateFor(i));
                    return rv;
                }
            });
            lv.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                    if (pos < hdr) return;
                    sel = pos - hdr;
                    paint();
                    // moving up onto the first row: bring the header back into view
                    if (sel == 0 && hdr > 0) lv.smoothScrollToPosition(0);
                }

                public void onNothingSelected(AdapterView<?> p) {
                }
            });
            lv.setOnItemClickListener(new AdapterView.OnItemClickListener() {
                public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                    int i = pos - hdr;
                    if (i >= 0 && i < rows.size() && rows.get(i).action != null) rows.get(i).action.run();
                }
            });
            lv.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                public void onFocusChange(View v, boolean has) {
                    paint();
                }
            });
        }

        int stateFor(int i) {
            return i == sel ? (lv.hasFocus() ? 1 : 2) : 0;
        }

        void paint() {
            int first = lv.getFirstVisiblePosition() - hdr;
            for (int i = 0; i < lv.getChildCount(); i++) {
                View ch = lv.getChildAt(i);
                int ri = first + i;
                if (ch instanceof RowView && ri >= 0 && ri < rows.size()) ((RowView) ch).bind(rows.get(ri), stateFor(ri));
            }
        }

        /** Non-selectable header at the top of the list (scrolls away with it). */
        void addHeader(View v) {
            lv.addHeaderView(v, null, false);
            hdr++;
            v.measure(View.MeasureSpec.makeMeasureSpec(getResources().getDisplayMetrics().widthPixels, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            hdrHeight += v.getMeasuredHeight();
        }

        void set(List<Row> r) {
            rows.clear();
            rows.addAll(r);
            sel = 0;
            lv.setAdapter(lv.getAdapter() instanceof android.widget.HeaderViewListAdapter
                    ? ((android.widget.HeaderViewListAdapter) lv.getAdapter()).getWrappedAdapter() : lv.getAdapter());
            // select the first song but keep the header in view (no jump after opening)
            if (hdr > 0) lv.setSelectionFromTop(hdr, hdrHeight);
            else lv.setSelection(0);
        }

        /** phone-keypad letter jump: 2=abc 3=def 4=ghi 5=jkl 6=mno 7=pqrs 8=tuv 9=wxyz */
        boolean jump(int keyCode) {
            String letters;
            switch (keyCode) {
                case KeyEvent.KEYCODE_2: letters = "abc"; break;
                case KeyEvent.KEYCODE_3: letters = "def"; break;
                case KeyEvent.KEYCODE_4: letters = "ghi"; break;
                case KeyEvent.KEYCODE_5: letters = "jkl"; break;
                case KeyEvent.KEYCODE_6: letters = "mno"; break;
                case KeyEvent.KEYCODE_7: letters = "pqrs"; break;
                case KeyEvent.KEYCODE_8: letters = "tuv"; break;
                case KeyEvent.KEYCODE_9: letters = "wxyz"; break;
                default: return false;
            }
            int n = rows.size();
            for (int k = 1; k <= n; k++) {
                int i = (sel + k) % n;
                String t = rows.get(i).text.toLowerCase(Locale.ROOT);
                if (t.length() > 0 && letters.indexOf(t.charAt(0)) >= 0) {
                    lv.setSelection(i + hdr);
                    return true;
                }
            }
            return true;
        }
    }

    // ================= screens =================

    final class MenuScreen extends Screen {
        final LinearLayout box = new LinearLayout(MainActivity.this);
        final EditText et = new EditText(MainActivity.this);
        final RowList rl = new RowList(MainActivity.this);
        List<Song> hits = new ArrayList<>();
        String query = "";

        MenuScreen() {
            title = "Dura Player";
            lbl = new String[]{"Search", "OK", "Hide"};
            box.setOrientation(LinearLayout.VERTICAL);
            et.setId(View.generateViewId());
            et.setSingleLine(true);
            et.setHint("Search songs, artists, albums");
            et.setHintTextColor(DIM);
            et.setTextColor(FG);
            ts(et, 15);
            et.setInputType(InputType.TYPE_CLASS_TEXT);
            et.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_ACTION_SEARCH);
            StateListDrawable sl = new StateListDrawable();
            sl.addState(new int[]{android.R.attr.state_focused}, new ColorDrawable(Color.rgb(84, 92, 100)));
            sl.addState(new int[]{}, new ColorDrawable(Color.rgb(44, 47, 50)));
            et.setBackground(sl);
            et.setPadding(dp(8), dp(5), dp(8), dp(5));
            et.setNextFocusDownId(rl.lv.getId());
            rl.lv.setNextFocusUpId(et.getId());
            et.addTextChangedListener(new TextWatcher() {
                public void beforeTextChanged(CharSequence s, int a, int b, int c) {
                }

                public void onTextChanged(CharSequence s, int a, int b, int c) {
                }

                public void afterTextChanged(Editable s) {
                    String q = s.toString().trim();
                    if (q.equals(query)) return;
                    if (q.length() == 0) rl.sel = 0;
                    query = q;
                    refresh();
                }
            });
            et.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                public void onFocusChange(View v, boolean has) {
                    if (has) {
                        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                        if (imm != null) imm.showSoftInput(et, 0);
                    }
                }
            });
            box.addView(et, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            box.addView(rl.lv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            refresh();
        }

        void focusSearch() {
            et.requestFocus();
        }

        /** Artists, albums and songs matching what's typed. */
        void showResults() {
            String[] words = query.toLowerCase(Locale.ROOT).split("\\s+");
            List<Row> rows = new ArrayList<>();
            TreeMap<String, Song> artists = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            TreeMap<String, Integer> counts = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (Song s : songs) {
                if (!matches(s.artist, words)) continue;
                if (!artists.containsKey(s.artist)) artists.put(s.artist, s);
                Integer n = counts.get(s.artist);
                counts.put(s.artist, n == null ? 1 : n + 1);
            }
            for (final Map.Entry<String, Song> en : artists.entrySet()) {
                rows.add(new Row(en.getKey(), "Artist - " + counts.get(en.getKey()) + " songs", new Runnable() {
                    public void run() {
                        push(artistPage(en.getKey()));
                    }
                }).art(en.getValue().path));
            }
            for (final List<Song> l : releases()) {
                final Song f = l.get(0);
                if (l.size() < 2 || !matches(f.album, words)) continue;
                rows.add(new Row(f.album, "Album - " + f.artist, new Runnable() {
                    public void run() {
                        push(new SongListScreen("Album", l, false, f));
                    }
                }).art(f.path));
            }
            hits = new ArrayList<>();
            for (Song s : songs) {
                if (matches(s.title + " " + s.artist + " " + s.album, words)) hits.add(s);
                if (hits.size() >= 100) break;
            }
            for (int i = 0; i < hits.size(); i++) {
                final int idx = i;
                Song s = hits.get(i);
                rows.add(new Row(s.title, s.artist + " - " + s.album, new Runnable() {
                    public void run() {
                        playFrom(hits, idx);
                    }
                }).art(s.path));
            }
            if (rows.isEmpty()) rows.add(new Row("(no matches)", null, null));
            rl.set(rows);
        }

        boolean matches(String text, String[] words) {
            String h = text.toLowerCase(Locale.ROOT);
            for (String w : words) if (!h.contains(w)) return false;
            return true;
        }

        void refresh() {
            if (query.length() > 0) {
                showResults();
                return;
            }
            List<Row> r = new ArrayList<>();
            Song nowSong = svc == null ? null : svc.current();
            r.add(new Row("1 Now Playing", nowSong == null ? "nothing yet" : nowSong.title, new Runnable() {
                public void run() {
                    push(new NowPlayingScreen());
                }
            }));
            r.add(new Row(loading ? "2 Songs  (loading...)" : "2 Songs  (" + songs.size() + ")", null, new Runnable() {
                public void run() {
                    push(new SongListScreen("Songs", songs));
                }
            }));
            r.add(new Row("3 Artists", null, new Runnable() {
                public void run() {
                    push(artistsScreen());
                }
            }));
            r.add(new Row("4 Albums", null, new Runnable() {
                public void run() {
                    push(albumsScreen());
                }
            }));
            r.add(new Row(loading ? "5 Singles" : "5 Singles  (" + countSingles() + ")", null, new Runnable() {
                public void run() {
                    push(singlesScreen());
                }
            }));
            r.add(new Row("6 Keys help", null, new Runnable() {
                public void run() {
                    push(new HelpScreen());
                }
            }));
            int keep = rl.sel;
            rl.set(r);
            if (keep < r.size()) rl.lv.setSelection(keep);
        }

        View view() {
            return box;
        }

        View focusTarget() {
            return rl.lv;   // start on "Now Playing", not in the search box
        }

        void onShow() {
            refresh();
        }

        void onHide() {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(et.getWindowToken(), 0);
        }

        boolean onKey(int code, KeyEvent e, boolean typing) {
            if (typing && (code == KeyEvent.KEYCODE_DPAD_DOWN || (code == KeyEvent.KEYCODE_DPAD_CENTER && rl.rows.size() > 0))) {
                rl.lv.requestFocus();
                return true;
            }
            if (!typing && query.length() == 0 && code >= KeyEvent.KEYCODE_1 && code <= KeyEvent.KEYCODE_6) {
                int i = code - KeyEvent.KEYCODE_1;
                if (i < rl.rows.size()) rl.rows.get(i).action.run();
                return true;
            }
            return false;
        }

        void leftAction() {
            if (et.hasFocus()) et.setText("");
            else et.requestFocus();
        }

        void rightAction() {
            if (query.length() > 0 || et.length() > 0) {
                et.setText("");     // clears the search and shows the menu again
                rl.lv.requestFocus();
            } else {
                moveTaskToBack(true);
            }
        }

        void centerAction() {
            if (et.hasFocus()) {
                rl.lv.requestFocus();
            } else if (rl.sel >= 0 && rl.sel < rl.rows.size() && rl.rows.get(rl.sel).action != null) {
                rl.rows.get(rl.sel).action.run();
            }
        }
    }

    private View albumHeader(final Song s, int count) {
        LinearLayout h = new LinearLayout(this);
        h.setOrientation(LinearLayout.VERTICAL);
        h.setBackgroundColor(BG);
        h.setPadding(dp(10), dp(8), dp(10), dp(8));
        final ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        img.setBackgroundColor(Color.rgb(60, 63, 66));
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(90), dp(90));
        ip.gravity = Gravity.CENTER_HORIZONTAL;
        h.addView(img, ip);
        Art.load(s.path, dp(90) * 2, new Art.Callback() {
            public void got(Bitmap b) {
                img.setImageBitmap(b);
            }
        });
        TextView name = new TextView(this);
        ts(name, 20);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setTextColor(FG);
        name.setGravity(Gravity.LEFT);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setText(s.album);
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        np.topMargin = dp(6);
        h.addView(name, np);
        TextView sub = new TextView(this);
        ts(sub, 13);
        sub.setTextColor(DIM);
        sub.setGravity(Gravity.LEFT);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        sub.setText(s.artist + " - " + count + " songs");
        h.addView(sub, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return h;
    }

    final class SongListScreen extends Screen {
        final RowList rl = new RowList(MainActivity.this);
        final List<Song> list;

        SongListScreen(String t, List<Song> l) {
            this(t, l, false);
        }

        /** withArt: show each song's own cover as a thumbnail (used for Singles) */
        SongListScreen(String t, List<Song> l, boolean withArt) {
            this(t, l, withArt, null);
        }

        /** albumHeader: show the album's cover on top with its name (and artist) left-aligned underneath, like Spotify */
        SongListScreen(String t, List<Song> l, boolean withArt, Song albumHeader) {
            title = t;
            list = l;
            if (albumHeader != null) rl.addHeader(albumHeader(albumHeader, l.size()));
            lbl = new String[]{"Menu", "Play", "Back"};
            List<Row> rows = new ArrayList<>();
            for (int i = 0; i < l.size(); i++) {
                final int idx = i;
                Song s = l.get(i);
                Row r = new Row(s.title, s.artist, new Runnable() {
                    public void run() {
                        playFrom(list, idx);
                    }
                });
                if (withArt) r.art(s.path);
                rows.add(r);
            }
            if (rows.isEmpty()) rows.add(new Row("(no songs)", "add music, then reopen the app", null));
            rl.set(rows);
        }

        View view() {
            return rl.lv;
        }

        View focusTarget() {
            return rl.lv;
        }

        boolean onKey(int code, KeyEvent e, boolean typing) {
            return !typing && rl.jump(code);
        }

        void centerAction() {
            if (!rl.rows.isEmpty() && rl.rows.get(rl.sel).action != null) rl.rows.get(rl.sel).action.run();
        }
    }

    final class GroupListScreen extends Screen {
        final RowList rl = new RowList(MainActivity.this);

        GroupListScreen(String t, List<Row> rows) {
            title = t;
            lbl = new String[]{"Menu", "Open", "Back"};
            rl.set(rows);
        }

        View view() {
            return rl.lv;
        }

        View focusTarget() {
            return rl.lv;
        }

        boolean onKey(int code, KeyEvent e, boolean typing) {
            return !typing && rl.jump(code);
        }

        void centerAction() {
            if (!rl.rows.isEmpty() && rl.rows.get(rl.sel).action != null) rl.rows.get(rl.sel).action.run();
        }
    }

    private Screen artistsScreen() {
        TreeMap<String, List<Song>> m = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Song s : songs) {
            List<Song> l = m.get(s.artist);
            if (l == null) {
                l = new ArrayList<>();
                m.put(s.artist, l);
            }
            l.add(s);
        }
        List<Row> rows = new ArrayList<>();
        for (final Map.Entry<String, List<Song>> en : m.entrySet()) {
            final List<Song> l = en.getValue();
            sortByAlbumTrack(l);
            rows.add(new Row(en.getKey(), l.size() + " songs", new Runnable() {
                public void run() {
                    push(artistPage(en.getKey()));
                }
            }));
        }
        return new GroupListScreen("Artists", rows);
    }

    /** One artist: their albums first, then their singles, each with its cover art. */
    private Screen artistPage(String artist) {
        List<Row> rows = new ArrayList<>();
        final List<Song> singles = new ArrayList<>();
        List<List<Song>> mine = new ArrayList<>();
        for (List<Song> l : releases()) if (l.get(0).artist.equalsIgnoreCase(artist)) mine.add(l);
        final List<Song> all = new ArrayList<>();   // queue for "Play all": albums first, then singles
        for (List<Song> l : mine) if (l.size() >= 2) all.addAll(l);
        for (List<Song> l : mine) if (l.size() < 2) all.add(l.get(0));
        rows.add(new Row("Play all", all.size() + " songs", new Runnable() {
            public void run() {
                playFrom(all, 0);
            }
        }));
        for (final List<Song> l : mine) {
            if (l.size() < 2) {
                singles.add(l.get(0));
                continue;
            }
            final Song f = l.get(0);
            rows.add(new Row(f.album, "Album - " + l.size() + " songs", new Runnable() {
                public void run() {
                    push(new SongListScreen("Album", l, false, f));
                }
            }).art(f.path));
        }
        Collections.sort(singles, new Comparator<Song>() {
            public int compare(Song a, Song b) {
                return a.title.compareToIgnoreCase(b.title);
            }
        });
        for (int i = 0; i < singles.size(); i++) {
            final int idx = i;
            Song s = singles.get(i);
            rows.add(new Row(s.title, "Single", new Runnable() {
                public void run() {
                    playFrom(singles, idx);
                }
            }).art(s.path));
        }
        return new GroupListScreen(artist, rows);
    }

    /** All songs grouped into releases (album + artist), sorted by album name; each group sorted by track. */
    private List<List<Song>> releases() {
        LinkedHashMap<String, List<Song>> m = new LinkedHashMap<>();
        List<Song> sorted = new ArrayList<>(songs);
        Collections.sort(sorted, new Comparator<Song>() {
            public int compare(Song a, Song b) {
                int c = a.album.compareToIgnoreCase(b.album);
                return c != 0 ? c : a.artist.compareToIgnoreCase(b.artist);
            }
        });
        for (Song s : sorted) {
            String key = s.album + "\u0001" + s.artist;
            List<Song> l = m.get(key);
            if (l == null) {
                l = new ArrayList<>();
                m.put(key, l);
            }
            l.add(s);
        }
        List<List<Song>> out = new ArrayList<>(m.values());
        for (List<Song> l : out) sortByAlbumTrack(l);
        return out;
    }

    /** A "single" is a release with exactly one song. Everything with 2+ songs is an album/EP. */
    private int countSingles() {
        int n = 0;
        for (List<Song> l : releases()) if (l.size() == 1) n++;
        return n;
    }

    private Screen albumsScreen() {
        List<Row> rows = new ArrayList<>();
        for (final List<Song> l : releases()) {
            if (l.size() < 2) continue;
            final Song f = l.get(0);
            rows.add(new Row(f.album, f.artist + " - " + l.size() + " songs", new Runnable() {
                public void run() {
                    push(new SongListScreen("Album", l, false, f));
                }
            }).art(f.path));
        }
        if (rows.isEmpty()) rows.add(new Row("(no albums)", "releases with 2+ songs", null));
        return new GroupListScreen("Albums", rows);
    }

    private Screen singlesScreen() {
        final List<Song> singles = new ArrayList<>();
        for (List<Song> l : releases()) if (l.size() == 1) singles.add(l.get(0));
        Collections.sort(singles, new Comparator<Song>() {
            public int compare(Song a, Song b) {
                return a.title.compareToIgnoreCase(b.title);
            }
        });
        return new SongListScreen("Singles", singles, true);
    }

    private void sortByAlbumTrack(List<Song> l) {
        Collections.sort(l, new Comparator<Song>() {
            public int compare(Song a, Song b) {
                int c = a.album.compareToIgnoreCase(b.album);
                if (c != 0) return c;
                if (a.track != b.track) return a.track - b.track;
                return a.title.compareToIgnoreCase(b.title);
            }
        });
    }

    void playFrom(List<Song> list, int idx) {
        if (svc == null) {
            toast("Player not ready");
            return;
        }
        svc.setQueue(list, idx);
        if (!(cur instanceof NowPlayingScreen)) push(new NowPlayingScreen());
    }

    final class HelpScreen extends Screen {
        final TextView tv = new TextView(MainActivity.this);

        HelpScreen() {
            title = "Keys";
            lbl = new String[]{"Menu", "", "Back"};
            tv.setTextColor(FG);
            ts(tv, 15);
            tv.setPadding(dp(10), dp(6), dp(10), dp(6));
            tv.setFocusable(true);
            tv.setText("LISTS\nUp/Down  move\nOK  open / play\n2-9  jump to letter\n0  search\n\nNOW PLAYING\nOK  play / pause\nLeft  previous\nRight  next\nUp/Down  volume\n4 / 6  back / fwd 10s\n1  shuffle   2  repeat\n\nLeft softkey  Menu\nRight softkey  Back\n(shuffle on Now Playing)\nCLR key  always goes Back\n(on the main menu it hides\nthe app; music keeps playing)");
        }

        View view() {
            android.widget.ScrollView sv = new android.widget.ScrollView(MainActivity.this);
            sv.addView(tv);
            return sv;
        }

        View focusTarget() {
            return tv;
        }
    }

    /** Tiny drawn icon: kind 0 = shuffle (crossed arrows), kind 1 = repeat (loop; with a "1" for repeat-one). */
    final class ModeIcon extends View {
        final int kind;
        boolean one;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        ModeIcon(Context c, int kind) {
            super(c);
            this.kind = kind;
            setVisibility(View.GONE);
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            p.setColor(HI);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1.5f, w / 9f));
            p.setStrokeCap(Paint.Cap.ROUND);
            float a = w * 0.22f;
            if (kind == 0) {
                c.drawLine(0, h * 0.8f, w * 0.78f, h * 0.2f, p);
                c.drawLine(0, h * 0.2f, w * 0.78f, h * 0.8f, p);
                c.drawLine(w * 0.78f, h * 0.2f, w * 0.78f - a, h * 0.2f + 1, p);
                c.drawLine(w * 0.78f, h * 0.2f, w * 0.78f, h * 0.2f + a, p);
                c.drawLine(w * 0.78f, h * 0.8f, w * 0.78f - a, h * 0.8f - 1, p);
                c.drawLine(w * 0.78f, h * 0.8f, w * 0.78f, h * 0.8f - a, p);
            } else {
                c.drawRoundRect(new RectF(w * 0.05f, h * 0.2f, w * 0.95f, h * 0.8f), h * 0.3f, h * 0.3f, p);
                p.setStyle(Paint.Style.FILL);
                Path t = new Path();
                t.moveTo(w * 0.7f, h * 0.0f);
                t.lineTo(w * 0.7f, h * 0.4f);
                t.lineTo(w * 0.95f, h * 0.2f);
                t.close();
                c.drawPath(t, p);
                if (one) {
                    p.setTextSize(h * 0.55f);
                    p.setTextAlign(Paint.Align.CENTER);
                    p.setFakeBoldText(true);
                    c.drawText("1", w * 0.5f, h * 0.68f, p);
                }
            }
        }
    }

    final class NowPlayingScreen extends Screen {
        final LinearLayout box = new LinearLayout(MainActivity.this);
        final ImageView art = new ImageView(MainActivity.this);
        final TextView tTitle = new TextView(MainActivity.this);
        final TextView tArtist = new TextView(MainActivity.this);
        final TextView tAlbum = new TextView(MainActivity.this);
        final ProgressBar bar = new ProgressBar(MainActivity.this, null, android.R.attr.progressBarStyleHorizontal);
        final TextView tElapsed = new TextView(MainActivity.this);
        final TextView tTotal = new TextView(MainActivity.this);
        final ModeIcon icShuffle = new ModeIcon(MainActivity.this, 0);
        final ModeIcon icRepeat = new ModeIcon(MainActivity.this, 1);
        String shownPath = null;
        final Runnable tick = new Runnable() {
            public void run() {
                refreshProgress();
                ui.postDelayed(this, 500);
            }
        };

        NowPlayingScreen() {
            title = "Now Playing";
            lbl = new String[]{"Menu", "Pause", "Shuf: Off"};   // right softkey = shuffle (the phone's CLR key goes back)
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.CENTER_VERTICAL);   // spread any leftover space evenly top and bottom
            box.setBackgroundColor(BG);
            box.setFocusable(true);
            box.setPadding(dp(10), dp(6), dp(10), dp(6));
            int a = dp(128);
            art.setScaleType(ImageView.ScaleType.CENTER_CROP);
            art.setBackgroundColor(Color.rgb(60, 63, 66));
            box.addView(art, new LinearLayout.LayoutParams(a, a));
            style(tTitle, 20, FG, true, 1);
            style(tArtist, 16, HI, false, 1);
            style(tAlbum, 13, DIM, false, 1);
            style(tElapsed, 15, FG, false, 1);
            style(tTotal, 15, FG, false, 1);
            tElapsed.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            tTotal.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
            tElapsed.setMinWidth(dp(40));
            tTotal.setMinWidth(dp(40));
            // long titles scroll sideways instead of wrapping
            tTitle.setEllipsize(TextUtils.TruncateAt.MARQUEE);
            tTitle.setMarqueeRepeatLimit(-1);
            tTitle.setHorizontallyScrolling(true);
            tTitle.setSelected(true);
            box.addView(tTitle, wrap(dp(10)));
            // artist on the left, small shuffle / repeat icons on the right (only visible when on); album name not shown
            LinearLayout albumRow = new LinearLayout(MainActivity.this);
            albumRow.setOrientation(LinearLayout.HORIZONTAL);
            albumRow.setGravity(Gravity.CENTER_VERTICAL);
            albumRow.addView(tArtist, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(16), dp(14));
            ilp.leftMargin = dp(4);
            albumRow.addView(icShuffle, ilp);
            albumRow.addView(icRepeat, new LinearLayout.LayoutParams(dp(16), dp(14)));
            box.addView(albumRow, wrap(0));
            bar.setMax(1000);
            // time so far | progress bar | total length, all on one row
            LinearLayout row = new LinearLayout(MainActivity.this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.addView(tElapsed, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(0, dp(8), 1f);
            bp.leftMargin = dp(4);
            bp.rightMargin = dp(4);
            row.addView(bar, bp);
            row.addView(tTotal, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            box.addView(row, wrap(dp(12)));
        }

        void rightAction() {
            if (svc != null) svc.toggleShuffle();
        }

        void backAction() {
            back();
        }

        private LinearLayout.LayoutParams wrap(int top) {
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            p.topMargin = top;
            return p;
        }

        private void style(TextView t, int sp, int color, boolean bold, int lines) {
            ts(t, sp);
            t.setTextColor(color);
            t.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            t.setMaxLines(lines);
            t.setEllipsize(TextUtils.TruncateAt.END);
            if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        }

        View view() {
            return box;
        }

        View focusTarget() {
            return box;
        }

        void onShow() {
            refresh();
            ui.post(tick);
        }

        void onHide() {
            ui.removeCallbacks(tick);
        }

        void refresh() {
            Song s = svc == null ? null : svc.current();
            if (s == null) {
                tTitle.setText("Nothing playing");
                tArtist.setText("");
                tArtist.setText("Pick a song from the menu");
                art.setImageBitmap(null);
                shownPath = null;
            } else {
                tTitle.setText(s.title);
                tArtist.setText(s.artist);
                tAlbum.setText(s.album);
                if (!s.path.equals(shownPath)) {
                    shownPath = s.path;
                    final String want = s.path;
                    // keep the previous cover on screen until the new one is ready (clearing first made it flash blank)
                    Art.load(s.path, dp(128) * 2, new Art.Callback() {
                        public void got(Bitmap b) {
                            if (want.equals(shownPath)) art.setImageBitmap(b);
                        }
                    });
                }
            }
            boolean playing = svc != null && svc.isPlaying();
            lbl[1] = playing ? "Pause" : "Play";
            lbl[2] = svc != null && svc.shuffleOn() ? "Shuf: On" : "Shuf: Off";
            updateSoftkeys();
            icShuffle.setVisibility(svc != null && svc.shuffleOn() ? View.VISIBLE : View.GONE);
            int rm = svc == null ? PlaybackService.REPEAT_OFF : svc.repeatMode();
            icRepeat.one = rm == PlaybackService.REPEAT_ONE;
            icRepeat.setVisibility(rm == PlaybackService.REPEAT_OFF ? View.GONE : View.VISIBLE);
            icRepeat.invalidate();
            refreshProgress();
        }

        void refreshProgress() {
            if (svc == null) return;
            int d = svc.duration(), p = svc.position();
            bar.setProgress(d > 0 ? (int) (p * 1000L / d) : 0);
            tElapsed.setText(fmt(p));
            tTotal.setText(fmt(d));
        }

        String fmt(int ms) {
            int s = ms / 1000;
            return (s / 60) + ":" + (s % 60 < 10 ? "0" : "") + (s % 60);
        }

        boolean onKey(int code, KeyEvent e, boolean typing) {
            if (svc == null) return false;
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_5:
                    if (getCurrentFocus() instanceof TextView && getCurrentFocus() != box && code != KeyEvent.KEYCODE_5) return false;
                    svc.togglePlay();
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                case KeyEvent.KEYCODE_7:
                    svc.prev();
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                case KeyEvent.KEYCODE_9:
                    svc.next();
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI);
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI);
                    return true;
                case KeyEvent.KEYCODE_4:
                    svc.seekBy(-10000);
                    return true;
                case KeyEvent.KEYCODE_6:
                    svc.seekBy(10000);
                    return true;
                case KeyEvent.KEYCODE_1:
                    svc.toggleShuffle();
                    return true;
                case KeyEvent.KEYCODE_2:
                    svc.cycleRepeat();
                    return true;
                default:
                    return false;
            }
        }

        void centerAction() {
            if (svc != null) svc.togglePlay();
        }
    }
}
