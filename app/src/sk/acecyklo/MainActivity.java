package sk.acecyklo;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.provider.Settings;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MotionEvent;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

public class MainActivity extends Activity implements Tracker.Listener, Dashboard.EditListener, MapView.WptListener {

    private static final int M_MODE = 1, M_MAP = 2, M_ROUTE = 3, M_NIGHT = 4, M_SCREEN = 5, M_LAYOUT = 6, M_EXIT = 7,
            M_WPT = 8, M_SLEEP = 9, M_OLDBAT = 10, M_ROT = 11, M_VOICE = 12, M_SENTRY = 13, M_QUEST = 14, M_CENTER = 15,
            M_WALK = 16, M_AZOOM = 17, M_WIGLE = 18, M_FREE = 19, M_ALERTS = 20;
    private static final int[] ALERT_NAMES = {R.string.alerts_full, R.string.alerts_vehicle, R.string.alerts_text};
    private AlertDialog wDialog;

    private Tracker t;
    private MapView map;
    private Dashboard dash;
    private Button bStart, bOut, bIn, bMark, bNote;
    private Photo photo;
    private FrameLayout area, camUi;
    private TextView camInfo;
    private Button bCamFlash;
    private int camShots;
    private SharedPreferences sp;
    private final Handler h = new Handler();
    private boolean full, night, keepOn = true, gpsAsked;
    private int gpsKey = -1;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            dash.invalidate();
            if (!t.hasFix() && !full) {
                // the "Looking for GPS… satellites" text - redraw only when it changes
                int k = (t.gpsEnabled() ? 1 << 20 : 0) | t.satUsed << 10 | t.satSeen;
                if (k != gpsKey) { gpsKey = k; map.invalidate(); }
            } else gpsKey = -1;
            if (!map.follow && !full && t.hasFix()) {
                if (map.autoCenterS > 0 && System.currentTimeMillis() - map.lastTouch >= map.autoCenterS * 1000L) map.center();
                else map.invalidate();    // countdown in the text
            }
            updateButtons();
            h.postDelayed(this, 1000);
        }
    };


    // ------------------------------------------------------------ life cycle

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        t = Tracker.get(this);
        sp = getSharedPreferences("cfg", MODE_PRIVATE);
        full = sp.getBoolean("full", false);
        night = sp.getBoolean("night", false);
        keepOn = sp.getBoolean("keepOn", true);
        t.autoSleep = sp.getBoolean("autoSleep", true);
        t.oldBattery = sp.getBoolean("oldBat", false);
        t.voice.enabled = sp.getBoolean("voice", true);
        t.questsOn = sp.getBoolean("quests", true);
        t.setWalk(sp.getBoolean("walk", false));
        t.free = sp.getBoolean("free", false);
        t.setAlertMode(sp.getInt("alerts", 1));
        // bike computer: the app right after the display turns on, without swiping the lock
        // (a lock without a password unlocks straight away - otherwise the messages would not be visible through it)
        // a 16-bit window like the tiles: drawing without the 565 -> 8888 conversion, half the memory transfers
        getWindow().setFormat(PixelFormat.RGB_565);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);

        if (Storage.ok()) {
            Storage.init();
            if (t.state == Tracker.IDLE) Gpx.repairAll(Storage.dir(Storage.TRACKS));
            t.marks.load();
        } else {
            toast(App.s(R.string.sd_unavailable_all));
        }

        buildUi();
        t.notes.load();
        t.notes.listener = new Notes.Listener() {
            @Override public void onNoteSaved(Notes.Note n, boolean limit) {
                if (n == null) map.flash(App.s(limit ? R.string.note_stopped_not_saved : R.string.note_too_short), 5000);
                else map.flash(limit ? App.s(R.string.note_saved_limit, t.notes.list.size(), n.sec)
                        : App.s(R.string.note_saved, t.notes.list.size(), n.sec)
                          + (Double.isNaN(n.lat) ? App.s(R.string.no_position) : ""), 5000);
                updateButtons();
                map.invalidate();
            }
        };

        map.zoom = sp.getInt("zoom", 14);
        map.cLat = sp.getFloat("lat", 48.1486f);
        map.cLon = sp.getFloat("lon", 17.1077f);
        String mapFile = Storage.migratePath(sp.getString("mapFile", null));
        if (mapFile == null) autoPickMap();
        else if (mapFile.length() > 0 && new File(mapFile).exists()) openMap(new File(mapFile), false);
        String routeFile = Storage.migratePath(sp.getString("routeFile", null));
        if (routeFile != null && t.routeName == null && new File(routeFile).exists()) loadRoute(new File(routeFile), false);

        applyMode();
        dash.setNight(night);

        // tile benchmark for development (Bench.java)
        final String bench = getIntent().getStringExtra("bench");
        if (bench != null && Storage.ok()) {
            final int bz = getIntent().getIntExtra("benchz", 16);
            toast(App.s(R.string.benchmarking));
            new Thread() { @Override public void run() { Bench.run(bench, bz); } }.start();
        }

        // a ride was running but the process ended (crash, the system killed it) -> continue
        if (t.state == Tracker.IDLE && sp.getBoolean("rec", false) && Storage.ok()) {
            t.restoreAfterCrash();
            t.alert(App.s(R.string.ride_restored), Tracker.T_WARN, new long[]{0, 300, 150, 300}, R.raw.ride_restored);
            updateButtons();
        }
    }

    private void buildUi() {
        float dp = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF000000);

        area = new FrameLayout(this);
        map = new MapView(this, t);
        map.wptListener = this;
        map.autoRotate = sp.getBoolean("autoRotate", true);
        map.autoCenterS = sp.getInt("autoCenter", 20);
        map.autoZoom = sp.getBoolean("autoZoom", true);
        dash = new Dashboard(this);
        dash.tracker = t;
        dash.map = map;
        dash.editListener = this;
        // the camera preview (SurfaceView) is added only when opened: while it is in the window, Android 2.3
        // forces an RGBA_8888 window and the map would not draw into a 16-bit window
        photo = new Photo(this);
        area.addView(map, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, ViewGroup.LayoutParams.FILL_PARENT));
        area.addView(dash, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));
        // camera controls over the preview (hidden)
        camUi = new FrameLayout(this);
        camInfo = new TextView(this);
        camInfo.setTextColor(0xFFFFFFFF);
        camInfo.setTextSize(15);
        camInfo.setBackgroundColor(0x99000000);
        camInfo.setPadding((int) (8 * dp), (int) (4 * dp), (int) (8 * dp), (int) (4 * dp));
        camUi.addView(camInfo, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));
        LinearLayout camBar = new LinearLayout(this);
        Button bCamClose = button(camBar, App.s(R.string.close), 1), bCamShoot = button(camBar, App.s(R.string.take_photo), 1.3f);
        bCamFlash = button(camBar, App.s(R.string.with_flash), 1.4f);
        camUi.addView(camBar, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, (int) (60 * dp), Gravity.BOTTOM));
        camUi.setVisibility(View.GONE);
        area.addView(camUi, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, ViewGroup.LayoutParams.FILL_PARENT));
        bCamClose.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { closeCamera(); }
        });
        bCamShoot.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { shootPhoto(false); }
        });
        bCamFlash.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { shootPhoto(true); }
        });
        photo.view.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { shootPhoto(false); }
        });
        root.addView(area, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, 0, 1f));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bStart = button(bar, App.s(R.string.start), 3.6f);
        bOut = button(bar, "–", 1.6f);
        bIn = button(bar, "+", 1.6f);
        bMark = button(bar, App.s(R.string.mark), 3f);     // walking only
        bNote = button(bar, App.s(R.string.note_btn), 3f);       // map centre = double-tap on the map
        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, (int) (50 * dp)));

        bStart.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startPause(); }
        });
        bIn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { map.zoomBy(1); }
        });
        bOut.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { map.zoomBy(-1); }
        });
        bNote.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleNote(); }
        });
        bNote.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) { openCamera(); return true; }
        });
        bMark.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { markDialog(); }
        });
        bMark.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) {
                if (t.marks.last == null) markDialog(); else addMark(t.marks.last);
                return true;
            }
        });
        setContentView(root);
    }

    private Button button(LinearLayout bar, String label, float weight) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(17);
        b.setSingleLine(true);
        b.setPadding(1, b.getPaddingTop(), 1, b.getPaddingBottom());
        bar.addView(b, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.FILL_PARENT, weight));
        return b;
    }

    @Override
    protected void onResume() {
        super.onResume();
        t.listener = this;
        t.setUiActive(true);
        if (t.screenSleep) t.userWoke();        // the user switched the display on (button)
        else if (t.wakeMsg != null) { toast(t.wakeMsg); map.flash(t.wakeMsg, 15000); }
        t.wakeMsg = null;
        applyScreen();
        h.post(tick);
        if (t.arrivePending >= 0 && t.wp != null && t.arrivePending < t.wp.length) {
            int i = t.arrivePending;
            t.arrivePending = -1;
            showWpt(i);
        }
        if (!t.gpsEnabled() && !gpsAsked) {
            gpsAsked = true;
            new AlertDialog.Builder(this)
                .setTitle(App.s(R.string.gps_off))
                .setMessage(App.s(R.string.gps_off_msg))
                .setPositiveButton(App.s(R.string.settings), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
                    }
                })
                .setNegativeButton(App.s(R.string.not_now), null)
                .show();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (photo.isOpen()) closeCamera();
        t.listener = null;
        t.setUiActive(false);
        h.removeCallbacks(tick);
        gpsAsked = false;
        sp.edit()
            .putInt("zoom", map.zoom)
            .putFloat("lat", (float) map.cLat)
            .putFloat("lon", (float) map.cLon)
            .commit();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        t.notes.listener = null;
        if (t.notes.recording()) t.notes.stop(t.hasFix() ? t.fix : null);
        map.shutdown();
    }

    @Override
    public void onTrackerUpdate() {
        if (!full) map.invalidate();
        dash.invalidate();
    }

    @Override
    public void onSleepChange(boolean sleep, String msg) {
        if (sleep) {
            toast(App.s(R.string.sleep_toast, t.sleepLen / 1000.0, (int) t.wakeBefore()));
            map.flash(App.s(R.string.sleep_flash, t.sleepLen / 1000.0), 30000);
        } else if (msg != null) { toast(msg); map.flash(msg, 15000); t.wakeMsg = null; }
        else map.flash(null, 0);
        applyScreen();
    }

    /** Display: always on / by the system; in the power-saving mode dimmed and off after the timeout. */
    private void applyScreen() {
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        if (t.screenSleep) {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            lp.screenBrightness = 0.05f;
        } else {
            if (keepOn) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        }
        getWindow().setAttributes(lp);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        if (t.screenSleep) {
            // a touch on the dimmed display = I want to see it
            t.userWoke();
            applyScreen();
            return true;
        }
        return super.dispatchTouchEvent(e);
    }

    @Override
    public void onCue(String text) { map.flash(text, 12000); }

    @Override
    public void onArrive(int i) {
        showWpt(i);
    }

    @Override
    public void onWptTap(int i) { showWpt(i); }

    @Override
    public void onQuestTap(int i) { showQuest(i); }

    /** Long press on the map: navigate to this place (or cancel the navigation to the point from the map). */
    @Override
    public void onMapLongPress(final double lat, final double lon) {
        final boolean has = t.gotoWp != null;
        String title = App.s(R.string.goto_title, lat, lon);
        if (t.hasFix()) {
            float[] r = new float[1];
            android.location.Location.distanceBetween(t.fix.getLatitude(), t.fix.getLongitude(), lat, lon, r);
            title += "  (" + App.s(R.string.goto_away, Fields.dist(r[0])) + ")";
        }
        String[] items = has ? new String[]{App.s(R.string.goto_here), App.s(R.string.goto_cancel)}
                             : new String[]{App.s(R.string.goto_here)};
        new AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(items, new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int which) {
                    if (which == 0) {
                        t.setGoto(lat, lon);
                        if (t.gotoWp != null) toast(App.s(R.string.goto_set, Fields.dist(t.wDist)));
                    } else {
                        t.clearGoto();
                        toast(App.s(R.string.goto_cleared));
                    }
                    map.invalidate();
                    dash.invalidate();
                }
            })
            .setNegativeButton(App.s(R.string.close), null)
            .show();
    }

    @Override
    public void onGotoTap() {
        new AlertDialog.Builder(this)
            .setTitle(App.s(R.string.goto_point) + "  " + Fields.dist(t.wDist))
            .setMessage(App.s(R.string.goto_title, t.gotoWp.lat, t.gotoWp.lon))
            .setPositiveButton(App.s(R.string.goto_cancel), new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int w) {
                    t.clearGoto();
                    map.invalidate();
                    dash.invalidate();
                }
            })
            .setNegativeButton(App.s(R.string.close), null)
            .show();
    }

    /** Detail of a small task: what to add, fixme, link; Done / Note. */
    private void showQuest(final int i) {
        if (t.qp == null || i < 0 || i >= t.qp.length) return;
        if (wDialog != null && wDialog.isShowing()) wDialog.dismiss();
        final Gpx.Wpt w = t.qp[i];
        float dp = getResources().getDisplayMetrics().density;
        int pad = (int) (10 * dp);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, pad / 2);
        String state;
        if (t.fix != null) {
            float[] r = new float[2];
            android.location.Location.distanceBetween(t.fix.getLatitude(), t.fix.getLongitude(), w.lat, w.lon, r);
            state = Fields.dist(r[0]) + " " + Fields.dir((r[1] + 360) % 360);
        } else state = App.s(R.string.position_unknown);
        if (t.qDone[i]) state += App.s(R.string.state_done);
        box.addView(text(state, 14, true, 0xFFFFA040));
        box.addView(text(w.cmt.replaceFirst("^(Add|Doplň): ", "$1:\n"), 18, false, 0xFFFFFFFF));
        if (w.desc.length() > 0) box.addView(text(w.desc, 13, false, 0xFFB0B0B0));
        if (w.link.length() > 0) box.addView(text(w.link, 12, false, 0xFF909090));
        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        sv.setBackgroundColor(0xFF202020);   // the texts are light; the Ace has a white dialog
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, 0, 1f));
        LinearLayout row1 = new LinearLayout(this), row2 = new LinearLayout(this);
        outer.addView(row1, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, (int) (58 * dp)));
        outer.addView(row2, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, (int) (54 * dp)));
        Button bDone = button(row1, App.s(t.qDone[i] ? R.string.not_done : R.string.done), 1);
        Button bNote = button(row2, App.s(t.notes.recording() ? R.string.stop_recording : R.string.voice_note), 1.3f);
        Button bClose = button(row2, App.s(R.string.close), 1);
        final AlertDialog d = new AlertDialog.Builder(this).setTitle(w.name).setView(outer).create();
        bDone.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                d.dismiss();
                boolean nowDone = !t.qDone[i];
                t.markQuest(i, nowDone);
                logLine(nowDone ? "task done" : "task undone", "-", w);
                map.invalidate();
            }
        });
        bNote.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                d.dismiss();
                if (!t.notes.recording()) logLine("task note", "-", w);
                toggleNote();
            }
        });
        bClose.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { d.dismiss(); }
        });
        wDialog = d;
        d.show();
    }

    // ------------------------------------------------------------ ride

    private void startPause() {
        if (t.state == Tracker.IDLE) {
            if (!Storage.ok()) toast(App.s(R.string.sd_unavailable_ride));
            t.start();
            toast(App.s(R.string.recording_started));
        } else {
            rideDialog(false);
            return;
        }
        rideChanged();
    }

    private void rideChanged() {
        updateButtons();
        dash.invalidate();
        map.invalidate();
        applyScreen();
    }

    /** Ride summary for the dialogs: "12.4 km · 0:48:10". */
    private String rideSummary() {
        long sec = t.totalMs() / 1000;
        return String.format(Locale.getDefault(), "%.1f km · %d:%02d:%02d", t.distance / 1000, sec / 3600, sec / 60 % 60, sec % 60);
    }

    /**
     * Ride menu (the Pause/Resume button, MENU -> Exit): pause/resume, save and end,
     * discard (with a confirmation); when leaving the app also "keep running in the background".
     */
    private void rideDialog(final boolean exit) {
        if (t.state == Tracker.IDLE) { if (exit) finish(); return; }
        final ArrayList<String> items = new ArrayList<String>();
        final ArrayList<Integer> acts = new ArrayList<Integer>();
        final int PAUSE = 0, RESUME = 1, SAVE = 2, DISCARD = 3, BACKGROUND = 4, END_EMPTY = 5;
        if (!exit) {
            if (t.state == Tracker.RECORDING) { items.add(App.s(R.string.pause_ride)); acts.add(PAUSE); }
            else { items.add(App.s(R.string.resume_ride)); acts.add(RESUME); }
        }
        if (t.hasPoints()) {
            items.add(App.s(R.string.save_and_end)); acts.add(SAVE);
            items.add(App.s(R.string.discard_ride)); acts.add(DISCARD);
        } else {
            items.add(App.s(R.string.end_empty)); acts.add(END_EMPTY);
        }
        if (exit) { items.add(App.s(R.string.keep_in_background)); acts.add(BACKGROUND); }
        new AlertDialog.Builder(this)
            .setTitle(App.s(R.string.ride_title, rideSummary()) + (t.state == Tracker.PAUSED ? App.s(R.string.paused_suffix) : ""))
            .setItems(items.toArray(new String[0]), new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int which) {
                    switch (acts.get(which)) {
                        case PAUSE: t.pause(); break;
                        case RESUME: t.resume(); break;
                        case SAVE:
                        case END_EMPTY: {
                            File f = t.stop();
                            toast(f != null ? App.s(R.string.saved_file, f.getName()) : App.s(R.string.ride_no_points));
                            if (exit) { rideChanged(); finish(); return; }
                            break;
                        }
                        case DISCARD: confirmDiscard(exit); return;
                        case BACKGROUND:
                            moveTaskToBack(true);
                            toast(App.s(R.string.recording_in_background));
                            return;
                    }
                    rideChanged();
                }
            })
            .setNegativeButton(App.s(R.string.back), null)
            .show();
    }

    private void confirmDiscard(final boolean exit) {
        new AlertDialog.Builder(this)
            .setTitle(App.s(R.string.discard_title))
            .setMessage(App.s(R.string.discard_msg, rideSummary()))
            .setPositiveButton(App.s(R.string.discard), new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int w) {
                    t.discard();
                    toast(App.s(R.string.ride_discarded));
                    rideChanged();
                    if (exit) finish();
                }
            })
            .setNegativeButton(App.s(R.string.back), null)
            .show();
    }

    private void updateButtons() {
        switch (t.state) {
            case Tracker.RECORDING: setText(bStart, App.s(R.string.pause)); break;
            case Tracker.PAUSED: setText(bStart, App.s(R.string.resume)); break;
            default: setText(bStart, App.s(R.string.start));
        }
        if (t.notes.recording()) {
            long sec = t.notes.elapsed() / 1000;
            if (t.notes.elapsed() >= Notes.MAX_MS) { stopNote(); return; }
            setText(bNote, String.format(Locale.US, "■ %d:%02d", sec / 60, sec % 60));
            if (bNote.getCurrentTextColor() != 0xFFE00000) bNote.setTextColor(0xFFE00000);
        } else {
            setText(bNote, App.s(R.string.note_btn));
            if (bNote.getCurrentTextColor() != 0xFF000000) bNote.setTextColor(0xFF000000);
        }
    }

    /** setText only on a change: otherwise every tick redraws (and on 2.3 via relayout the map too). */
    private static void setText(TextView v, String s) {
        if (!s.contentEquals(v.getText())) v.setText(s);
    }

    // ------------------------------------------------------------ voice notes

    private void toggleNote() {
        if (t.notes.recording()) { stopNote(); return; }
        t.userWoke();
        String err = t.notes.start(t.hasFix() ? t.fix : null);
        if (err != null) { map.flash(err, 5000); t.beep(Tracker.T_WARN); return; }
        t.vibrate(new long[]{0, 80});
        map.flash(App.s(t.hasFix() ? R.string.recording_note : R.string.recording_note_no_gps), 4000);
        updateButtons();
    }

    /** Holding Note: camera preview over the map; tap/Take photo/volume = photo, Close/BACK = back to the map. */
    private void openCamera() {
        if (photo == null || photo.isOpen()) return;
        if (!Storage.ok()) { map.flash(App.s(R.string.sd_unavailable), 4000); return; }
        t.userWoke();
        t.vibrate(new long[]{0, 40});
        camShots = 0;
        photo.open(new Photo.Opened() {
            @Override public void opened(String err) {
                if (err != null) { closeCamera(); map.flash(err, 5000); t.vibrate(new long[]{0, 300, 150, 300}); }
                else { camStatus(null); bCamFlash.setVisibility(photo.hasFlash ? View.VISIBLE : View.GONE); }
            }
        });
        if (!photo.isOpen()) return;          // the error was already reported
        // preview over the whole map area in the right ratio (portrait: height = width * ratio)
        int w = area.getWidth(), hh = area.getHeight();
        int ph = Math.min(hh, Math.round(w * photo.aspect)), pw = Math.round(ph / photo.aspect);
        if (photo.view.getParent() == null) area.addView(photo.view, new FrameLayout.LayoutParams(pw, ph, Gravity.CENTER));
        else photo.view.setLayoutParams(new FrameLayout.LayoutParams(pw, ph, Gravity.CENTER));
        map.setVisibility(View.INVISIBLE);
        dash.setVisibility(View.GONE);
        area.bringChildToFront(photo.view);
        camUi.setVisibility(View.VISIBLE);
        area.bringChildToFront(camUi);
        camStatus(App.s(R.string.camera_starting));
    }

    private void camStatus(String msg) {
        String gps = t.hasFix() ? "GPS ±" + Math.round(t.fix.getAccuracy()) + " m" : App.s(R.string.no_gps);
        camInfo.setText(msg != null ? msg : App.s(R.string.camera_hint, gps)
                + (camShots > 0 ? App.s(R.string.saved_count, camShots) : ""));
    }

    private void shootPhoto(boolean flash) {
        if (photo == null || !photo.isOpen() || photo.busy()) return;
        final android.location.Location fix = t.hasFix() ? new android.location.Location(t.fix) : null;
        t.vibrate(new long[]{0, 40});
        camStatus(App.s(R.string.taking_photo));
        photo.shoot(fix, t.notes.newPhotoFile(), flash, new Photo.Done() {
            @Override public void done(File f, String err) {
                if (f == null) {
                    t.vibrate(new long[]{0, 300, 150, 300});
                    camStatus(err);
                    return;
                }
                Notes.Note n = t.notes.addPhoto(f, t.hasFix() ? t.fix : fix);
                camShots++;
                t.vibrate(new long[]{0, 80, 100, 80});
                camStatus(App.s(R.string.photo_saved, f.getName()) + (Double.isNaN(n.lat) ? App.s(R.string.no_position) : "")
                        + App.s(R.string.photo_next, camShots));
            }
        });
    }

    private void closeCamera() {
        photo.close();
        camUi.setVisibility(View.GONE);
        area.removeView(photo.view);      // the surface out of the window (the window can be 16-bit again)
        dash.setVisibility(View.VISIBLE);
        applyMode();
        if (camShots > 0) map.flash(App.s(R.string.photos_count, camShots), 3000);
        map.invalidate();
    }

    private void stopNote() {
        Notes.Note n = t.notes.stop(t.hasFix() ? t.fix : null);
        t.vibrate(new long[]{0, 80, 100, 80});
        if (n == null) map.flash(App.s(R.string.note_too_short), 4000);
        else map.flash(App.s(R.string.note_saved, t.notes.list.size(), n.sec)
                + (Double.isNaN(n.lat) ? App.s(R.string.no_position) : ""), 4000);
        updateButtons();
        map.invalidate();
    }

    // ------------------------------------------------------------ quick marks (walking)

    /** Grid of marks from AceCyklo/marks.txt; tap = save with the current position. */
    private void markDialog() {
        if (t.marks.presets.isEmpty()) t.marks.load();
        float dp = getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        final AlertDialog[] dh = new AlertDialog[1];
        LinearLayout row = null;
        int n = t.marks.presets.size();
        for (int i = 0; i < n; i++) {
            if (i % 2 == 0) {
                row = new LinearLayout(this);
                box.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, (int) (54 * dp)));
            }
            final Marks.Preset p = t.marks.presets.get(i);
            Button b = button(row, p.name, 1);
            b.setTextSize(15);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { dh[0].dismiss(); addMark(p); }
            });
        }
        if (n % 2 == 1) button(row, "", 1).setVisibility(View.INVISIBLE);
        LinearLayout last = new LinearLayout(this);
        box.addView(last, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, (int) (54 * dp)));
        Button bVoice = button(last, App.s(R.string.other_by_voice), 1.3f);
        Button bClose = button(last, App.s(R.string.close), 1);
        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        String acc = t.hasFix() ? "±" + Math.round(t.fix.getAccuracy()) + " m" : App.s(R.string.no_gps);
        dh[0] = new AlertDialog.Builder(this).setTitle(App.s(R.string.mark_title, acc)).setView(sv).create();
        bVoice.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dh[0].dismiss(); if (!t.notes.recording()) toggleNote(); }
        });
        bClose.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dh[0].dismiss(); }
        });
        dh[0].show();
    }

    /** Saves a mark; with the value "?" it asks first (the position is taken at the tap). */
    private void addMark(final Marks.Preset p) {
        final android.location.Location fix = t.hasFix() ? new android.location.Location(t.fix) : null;
        if (fix == null) { t.beep(Tracker.T_WARN); map.flash(App.s(R.string.mark_no_gps), 4000); return; }
        if (!p.asks()) { saveMark(p, p.tags, fix); return; }
        final android.widget.EditText ed = new android.widget.EditText(this);
        ed.setSingleLine(true);
        ed.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        final AlertDialog d = new AlertDialog.Builder(this)
            .setTitle(p.name)
            .setView(ed)
            .setPositiveButton(App.s(R.string.save), new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface dd, int w) {
                    String v = ed.getText().toString().trim();
                    if (v.length() == 0) { map.flash(App.s(R.string.empty_value), 3000); return; }
                    saveMark(p, Marks.fill(p.tags, v), fix);
                }
            })
            .setNegativeButton(App.s(R.string.cancel), null)
            .create();
        d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        d.show();
    }

    private void saveMark(Marks.Preset p, String tags, android.location.Location fix) {
        String err = t.marks.add(p, tags, fix);
        if (err != null) { t.beep(Tracker.T_WARN); map.flash(err, 4000); return; }
        t.vibrate(new long[]{0, 60, 80, 60});
        map.flash(App.s(R.string.mark_saved, t.marks.list.get(t.marks.list.size() - 1).name, Math.round(fix.getAccuracy())), 3000);
        map.invalidate();
    }

    // ------------------------------------------------------------ display mode

    /** Layout key: separate for map/data only and bicycle/walking. */
    private String layoutKey() { return (full ? "layout_full" : "layout_map") + (t.walk ? "_walk" : ""); }

    private String layoutDefault() {
        return t.walk ? (full ? Fields.DEFAULT_FULL_WALK : Fields.DEFAULT_MAP_WALK) : (full ? Fields.DEFAULT_FULL : Fields.DEFAULT_MAP);
    }

    private void applyMode() {
        dash.setFull(full);
        dash.setLayout(sp.getString(layoutKey(), layoutDefault()));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) dash.getLayoutParams();
        lp.height = full ? ViewGroup.LayoutParams.FILL_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT;
        dash.setLayoutParams(lp);
        map.setVisibility(full ? View.GONE : View.VISIBLE);
        int v = full ? View.GONE : View.VISIBLE;
        bIn.setVisibility(v);
        bOut.setVisibility(v);
        bMark.setVisibility(t.walk ? View.VISIBLE : View.GONE);
        if (!full) map.setTopInset(dash.getHeight());
    }

    private void saveLayout() {
        sp.edit().putString(layoutKey(), dash.getLayout()).commit();
    }

    // ------------------------------------------------------------ editing the cells

    @Override
    public void onEditCell(final int r, final int c) {
        String[] opts = {App.s(R.string.cell_change), App.s(R.string.cell_add_next), App.s(R.string.cell_add_row),
                         App.s(R.string.cell_row_up), App.s(R.string.cell_row_down), App.s(R.string.cell_remove)};
        new AlertDialog.Builder(this)
            .setTitle(Fields.label(dash.cell(r, c)))
            .setItems(opts, new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int which) {
                    switch (which) {
                        case 0: pickField(r, c, 0); break;
                        case 1: pickField(r, c, 1); break;
                        case 2: pickField(r, c, 2); break;
                        case 3: dash.moveRow(r, -1); saveLayout(); break;
                        case 4: dash.moveRow(r, 1); saveLayout(); break;
                        case 5: dash.removeCell(r, c); saveLayout(); break;
                    }
                }
            })
            .show();
    }

    /** mode 0 = change, 1 = add next to it, 2 = new row below */
    private void pickField(final int r, final int c, final int mode) {
        new AlertDialog.Builder(this)
            .setTitle(App.s(R.string.choose_value))
            .setItems(Fields.labels(), new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int which) {
                    String id = Fields.IDS[which];
                    boolean ok = true;
                    if (mode == 0) dash.setCell(r, c, id);
                    else if (mode == 1) ok = dash.addCell(r, c, id);
                    else ok = dash.addRow(r, id);
                    if (!ok) toast(App.s(mode == 1 ? R.string.max_cells : R.string.max_rows));
                    saveLayout();
                }
            })
            .show();
    }

    private void layoutMenu() {
        String[] opts = {App.s(R.string.add_row), App.s(R.string.reset_layout)};
        new AlertDialog.Builder(this)
            .setTitle(App.s(R.string.layout_title, App.s(full ? R.string.data_only_lc : R.string.map_lc)))
            .setItems(opts, new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int which) {
                    if (which == 0) pickField(dash.rowCount() - 1, 0, 2);
                    else {
                        dash.setLayout(layoutDefault());
                        saveLayout();
                    }
                }
            })
            .show();
    }

    // ------------------------------------------------------------ maps and routes

    private void autoPickMap() {
        if (!Storage.ok()) return;
        File[] maps = Storage.list(Storage.dir(Storage.MAPS), ".mbtiles", false);
        if (maps.length > 0) openMap(maps[0], false);
    }

    private void openMap(File f, boolean announce) {
        try {
            TileSource s = new TileSource(f);
            map.setSource(s);
            sp.edit().putString("mapFile", f.getPath()).commit();
            if (announce) toast(App.s(R.string.map_opened, f.getName(), s.minZoom, s.maxZoom));
        } catch (Exception e) {
            toast(App.s(R.string.map_failed, f.getName()));
        }
    }

    private void chooseMap() {
        if (!Storage.ok()) { toast(App.s(R.string.sd_unavailable)); return; }
        final File[] maps = Storage.list(Storage.dir(Storage.MAPS), ".mbtiles", false);
        if (maps.length == 0) {
            toast(App.s(R.string.no_maps));
            return;
        }
        String[] names = new String[maps.length + 1];
        names[0] = App.s(R.string.without_map);
        for (int i = 0; i < maps.length; i++) names[i + 1] = maps[i].getName();
        new AlertDialog.Builder(this)
            .setTitle(App.s(R.string.choose_map))
            .setItems(names, new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int which) {
                    if (which == 0) {
                        map.setSource(null);
                        sp.edit().putString("mapFile", "").commit();
                    } else openMap(maps[which - 1], true);
                }
            })
            .show();
    }

    private void chooseRoute() {
        if (!Storage.ok()) { toast(App.s(R.string.sd_unavailable)); return; }
        final ArrayList<File> files = new ArrayList<File>();
        final ArrayList<String> names = new ArrayList<String>();
        if (t.routeName != null) { files.add(null); names.add(App.s(R.string.cancel_route, t.routeName)); }
        for (File f : Storage.list(Storage.dir(Storage.NAVIGATION), ".gpx", false)) { files.add(f); names.add(f.getName()); }
        for (File f : Storage.list(Storage.dir(Storage.TRACKS), ".gpx", true)) {
            if (f.equals(t.gpxFile) && t.state != Tracker.IDLE) continue;
            files.add(f);
            names.add(App.s(R.string.ride_prefix, f.getName()));
        }
        if (files.isEmpty()) {
            toast(App.s(R.string.no_routes));
            return;
        }
        new AlertDialog.Builder(this)
            .setTitle(App.s(R.string.route_to_follow))
            .setItems(names.toArray(new String[names.size()]), new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int which) {
                    File f = files.get(which);
                    if (f == null) {
                        t.setRoute(null, null);
                        sp.edit().putString("routeFile", "").commit();
                        map.invalidate();
                    } else loadRoute(f, true);
                }
            })
            .show();
    }

    /** show = show the route on the map (switches off following the position while there is no GPS). */
    private void loadRoute(final File f, final boolean show) {
        new Thread() {
            @Override public void run() {
                Gpx.Route r = null;
                try { r = Gpx.parse(f); } catch (Exception e) { r = null; }
                final Gpx.Route res = r;
                final Gpx.Cues cues = Gpx.loadCues(f);
                h.post(new Runnable() {
                    @Override public void run() {
                        if (res == null || res.n == 0) { toast(App.s(R.string.no_route_points, f.getName())); return; }
                        if (t.free) { t.setRoute(null, null); t.routeName = f.getName(); }
                        else t.setRoute(res, f.getName());
                        java.util.ArrayList<Gpx.Wpt> main = new java.util.ArrayList<Gpx.Wpt>(), quests = new java.util.ArrayList<Gpx.Wpt>();
                        for (Gpx.Wpt w : res.wpts) ("task".equalsIgnoreCase(w.type) || "uloha".equalsIgnoreCase(w.type) ? quests : main).add(w);   // uloha = before 1.16
                        t.setWaypoints(main, f.getName());
                        t.setQuests(quests, f);
                        t.setCues(t.free ? null : cues);
                        sp.edit().putString("routeFile", f.getPath()).commit();
                        if (show && !t.hasFix()) {
                            map.follow = false;
                            map.cLat = res.lat[0];
                            map.cLon = res.lon[0];
                        }
                        map.invalidate();
                        String pts = (t.wp == null ? "" : App.s(R.string.route_points, t.wp.length)
                                        + (t.doneCount() > 0 ? App.s(R.string.route_points_done, t.doneCount()) : ""))
                                + (t.qp != null ? App.s(R.string.route_tasks, t.questsLeft()) : "")
                                + (t.free ? "" : cues != null ? App.s(R.string.route_cues, cues.n) : App.s(R.string.route_no_cues));
                        if (t.free) toast(App.s(R.string.points_loaded, f.getName(), pts));
                        else toast(App.s(R.string.route_loaded, f.getName(), t.rCum[t.rCum.length - 1] / 1000.0, pts));
                        map.invalidate();
                    }
                });
            }
        }.start();
    }

    // ------------------------------------------------------------ points of interest

    /** Point detail: task, description, distance and actions. */
    private void showWpt(final int i) {
        if (t.wp == null || i < 0 || i >= t.wp.length) return;
        if (wDialog != null && wDialog.isShowing()) wDialog.dismiss();
        final Gpx.Wpt w = t.wp[i];
        final boolean target = t.isRouteTarget(i);
        float dp = getResources().getDisplayMetrics().density;
        int pad = (int) (10 * dp);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, pad / 2);

        String state;
        float[] r = new float[2];
        if (t.fix != null) {
            android.location.Location.distanceBetween(t.fix.getLatitude(), t.fix.getLongitude(), w.lat, w.lon, r);
            state = Fields.dist(r[0]) + " " + Fields.dir((r[1] + 360) % 360);
        } else state = App.s(R.string.position_unknown);
        if (t.wDone[i]) state += App.s(R.string.state_done);
        else if (target) state += App.s(R.string.state_target);
        else if (t.wSkip[i]) state += App.s(R.string.state_skipped);
        if (t.wOff != null && t.wOff[i] > 30 && t.wOff[i] < 1e9)
            state += "\n" + App.s(R.string.from_route, Fields.dist((float) t.wOff[i])) + (t.optional(i) ? App.s(R.string.optional_manual) : "");
        box.addView(text(state, 14, true, 0xFFFFA040));
        if (w.cmt.length() > 0) {
            box.addView(text(App.s(R.string.what_to_do), 13, true, 0xFFB0B0B0));
            box.addView(text(w.cmt, 18, false, 0xFFFFFFFF));
        }
        if (w.desc.length() > 0) {
            box.addView(text(App.s(R.string.details), 13, true, 0xFFB0B0B0));
            box.addView(text(w.desc, 14, false, 0xFFE0E0E0));
        }
        if (w.link.length() > 0) box.addView(text(w.link, 12, false, 0xFF909090));
        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        sv.setBackgroundColor(0xFF202020);

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, 0, 1f));
        LinearLayout row1 = new LinearLayout(this), row2 = new LinearLayout(this);
        outer.addView(row1, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, (int) (58 * dp)));
        outer.addView(row2, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, (int) (54 * dp)));

        Button bDone = button(row1, App.s(t.wDone[i] ? R.string.not_done : (target ? R.string.done_next : R.string.done)), 1);
        Button bNav = button(row2, App.s(target ? R.string.skip : R.string.navigate_here), 1.4f);
        Button bClose = button(row2, App.s(R.string.close), 1);

        final AlertDialog d = new AlertDialog.Builder(this)
            .setTitle(t.number(i) + "/" + t.wp.length + "  " + w.name)
            .setView(outer)
            .create();
        bDone.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                d.dismiss();
                boolean nowDone = !t.wDone[i];
                t.markDone(i, nowDone);
                logWpt(i, nowDone);
                if (nowDone && (target || t.wTarget < 0))
                    toast(t.wTarget >= 0 ? App.s(R.string.next_point, t.number(t.wTarget), t.wp[t.wTarget].name)
                                         : App.s(R.string.all_points_done));
                map.invalidate();
                dash.invalidate();
            }
        });
        bNav.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                d.dismiss();
                if (target) t.skip(i); else t.navigateTo(i);
                if (t.wTarget >= 0 && t.wTarget != i) toast(App.s(R.string.target_point, t.number(t.wTarget), t.wp[t.wTarget].name));
                map.invalidate();
                dash.invalidate();
            }
        });
        bClose.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { d.dismiss(); }
        });
        wDialog = d;
        d.show();
    }

    private TextView text(String s, float size, boolean bold, int color) {
        TextView v = new TextView(this);
        v.setText(s);
        v.setTextSize(size);
        v.setTextColor(color);
        if (bold) v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setPadding(0, (int) (4 * getResources().getDisplayMetrics().density), 0, 0);
        return v;
    }

    /** The list of points in the order along the route. */
    private void listWpts() {
        if (t.wp == null) { toast(App.s(R.string.route_has_no_points)); return; }
        final int n = t.wp.length;
        String[] items = new String[n + 1];
        for (int k = 0; k < n; k++) {
            int i = t.wOrd[k];
            String d = "";
            if (t.fix != null) {
                float[] r = new float[1];
                android.location.Location.distanceBetween(t.fix.getLatitude(), t.fix.getLongitude(), t.wp[i].lat, t.wp[i].lon, r);
                d = " – " + Fields.dist(r[0]);
            }
            String st = t.wDone[i] ? App.s(R.string.list_done) : t.wSkip[i] ? App.s(R.string.list_skipped) : "";
            String off = t.optional(i) ? " (" + App.s(R.string.from_route, Fields.dist((float) t.wOff[i])) + ")" : "";
            items[k] = (t.isRouteTarget(i) ? "» " : "") + (k + 1) + ". " + st + t.wp[i].name + off + d;
        }
        items[n] = App.s(R.string.reset_all_done);
        new AlertDialog.Builder(this)
            .setTitle(App.s(R.string.points_title, t.doneCount(), n))
            .setItems(items, new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int which) {
                    if (which < n) showWpt(t.wOrd[which]);
                    else confirmResetDone();
                }
            })
            .show();
    }

    private void confirmResetDone() {
        new AlertDialog.Builder(this)
            .setTitle(App.s(R.string.reset_title))
            .setMessage(App.s(R.string.reset_msg))
            .setPositiveButton(App.s(R.string.reset), new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int w) { t.resetDone(); map.invalidate(); }
            })
            .setNegativeButton(App.s(R.string.back), null)
            .show();
    }

    /**
     * Writes the marking of a point to AceCyklo/points.txt (time from GPS) - for pairing
     * with photos from another phone later.
     */
    private void logWpt(int i, boolean done) {
        logLine(done ? "done" : "undone", String.valueOf(t.number(i)), t.wp[i]);
    }

    private void logLine(String what, String num, Gpx.Wpt w) {
        if (!Storage.ok()) return;
        long time = t.hasFix() ? t.fix.getTime() : System.currentTimeMillis();   // old position = old time
        String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(time));
        String line = ts + "\t" + what + "\t" + num + "\t" + w.name
                + "\t" + w.link + "\t" + String.format(Locale.US, "%.6f,%.6f", w.lat, w.lon) + "\n";
        try {
            java.io.Writer out = new java.io.OutputStreamWriter(new java.io.FileOutputStream(
                    new File(Storage.root(), "points.txt"), true), "UTF-8");
            out.write(line);
            out.close();
        } catch (Exception e) { /* SD card */ }
    }

    // ------------------------------------------------------------ menu and buttons

    @Override
    public boolean onCreateOptionsMenu(Menu m) {
        m.add(0, M_WPT, 0, App.s(R.string.m_points));
        m.add(0, M_SENTRY, 0, App.s(R.string.m_alarm));
        m.add(0, M_WALK, 0, App.s(R.string.m_mode));
        m.add(0, M_MODE, 0, App.s(R.string.m_data_only));
        m.add(0, M_MAP, 0, App.s(R.string.m_choose_map));
        m.add(0, M_ROUTE, 0, App.s(R.string.m_route));
        m.add(0, M_FREE, 0, App.s(R.string.m_nav));
        m.add(0, M_ALERTS, 0, App.s(R.string.m_alerts));
        m.add(0, M_NIGHT, 0, App.s(R.string.m_night));
        m.add(0, M_LAYOUT, 0, App.s(R.string.m_layout));
        m.add(0, M_SCREEN, 0, App.s(R.string.m_screen));
        m.add(0, M_VOICE, 0, App.s(R.string.m_voice));
        m.add(0, M_ROT, 0, App.s(R.string.m_rotation));
        m.add(0, M_CENTER, 0, App.s(R.string.m_auto_center));
        m.add(0, M_AZOOM, 0, App.s(R.string.m_auto_zoom));
        m.add(0, M_SLEEP, 0, App.s(R.string.m_power_save));
        m.add(0, M_OLDBAT, 0, App.s(R.string.m_old_battery));
        m.add(0, M_QUEST, 0, App.s(R.string.m_tasks_sc));
        m.add(0, M_WIGLE, 0, App.s(R.string.m_wigle));
        m.add(0, M_EXIT, 0, App.s(R.string.m_exit));
        return true;
    }

    /** State of a switch in the menu (the menu shows the state, not the action - a tap toggles it). */
    private static String onOff(boolean on) { return App.s(on ? R.string.on : R.string.off); }

    @Override
    public boolean onPrepareOptionsMenu(Menu m) {
        m.findItem(M_MODE).setTitle(App.s(full ? R.string.m_map : R.string.m_data_only));
        m.findItem(M_WALK).setTitle(App.s(R.string.m_mode_state, App.s(t.walk ? R.string.on_foot : R.string.bicycle)));
        m.findItem(M_NIGHT).setTitle(state(R.string.m_night, onOff(night)));
        m.findItem(M_SCREEN).setTitle(App.s(keepOn ? R.string.m_screen_on : R.string.m_screen_auto));
        m.findItem(M_VOICE).setTitle(state(R.string.m_voice, onOff(t.voice.enabled)));
        m.findItem(M_ROT).setTitle(state(R.string.m_rotation, onOff(map.autoRotate)));
        m.findItem(M_ROT).setVisible(!full);
        m.findItem(M_CENTER).setTitle(state(R.string.m_auto_center, map.autoCenterS > 0 ? map.autoCenterS + " s" : onOff(false)));
        m.findItem(M_CENTER).setVisible(!full);
        m.findItem(M_AZOOM).setTitle(state(R.string.m_auto_zoom, onOff(map.autoZoom)));
        m.findItem(M_AZOOM).setVisible(!full);
        m.findItem(M_OLDBAT).setTitle(state(R.string.m_old_battery, onOff(t.oldBattery)));
        m.findItem(M_SLEEP).setTitle(state(R.string.m_power_save, onOff(t.autoSleep)));
        m.findItem(M_QUEST).setTitle(state(R.string.m_tasks, onOff(t.questsOn))
                + (t.questsOn && t.qp != null ? App.s(R.string.tasks_left, t.questsLeft()) : ""));
        m.findItem(M_WIGLE).setTitle(state(R.string.m_wigle, onOff(t.wigle.enabled))
                + (t.wigle.enabled && t.state != Tracker.IDLE ? App.s(R.string.wigle_count, t.wigle.networks) : ""));
        m.findItem(M_MAP).setVisible(!full);
        m.findItem(M_ALERTS).setTitle(state(R.string.m_alerts, App.s(ALERT_NAMES[t.alertMode]))
                + (t.alertMode == 1 && t.inVehicle ? App.s(R.string.alerts_now_quiet) : ""));
        m.findItem(M_FREE).setTitle(state(R.string.m_nav, App.s(t.free ? R.string.nav_points : R.string.nav_route)));
        m.findItem(M_WPT).setVisible(t.wp != null);
        if (t.wp != null) m.findItem(M_WPT).setTitle(App.s(R.string.m_points_count, t.doneCount(), t.wp.length));
        return true;
    }

    /** "Name: state" of a menu switch. */
    private static String state(int name, String value) { return App.s(R.string.m_state, App.s(name), value); }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        switch (item.getItemId()) {
            case M_MODE:
                full = !full;
                sp.edit().putBoolean("full", full).commit();
                applyMode();
                return true;
            case M_WALK:
                t.setWalk(!t.walk);
                sp.edit().putBoolean("walk", t.walk).commit();
                applyMode();
                map.invalidate();
                toast(App.s(t.walk ? R.string.walk_on : R.string.bicycle_cap));
                return true;
            case M_MAP: chooseMap(); return true;
            case M_WPT: listWpts(); return true;
            case M_ROUTE: chooseRoute(); return true;
            case M_ALERTS:
                t.setAlertMode((t.alertMode + 1) % 3);
                sp.edit().putInt("alerts", t.alertMode).commit();
                toast(state(R.string.m_alerts, App.s(ALERT_NAMES[t.alertMode])));
                return true;
            case M_FREE: {
                t.free = !t.free;
                sp.edit().putBoolean("free", t.free).commit();
                String rf = sp.getString("routeFile", "");
                if (rf.length() > 0 && new File(rf).exists()) loadRoute(new File(rf), false);
                else toast(App.s(t.free ? R.string.nav_points_on : R.string.nav_route_on));
                map.invalidate();
                return true;
            }
            case M_NIGHT:
                night = !night;
                sp.edit().putBoolean("night", night).commit();
                dash.setNight(night);
                return true;
            case M_LAYOUT: layoutMenu(); return true;
            case M_SCREEN:
                keepOn = !keepOn;
                sp.edit().putBoolean("keepOn", keepOn).commit();
                applyScreen();
                toast(App.s(keepOn ? R.string.screen_stays_on : R.string.screen_auto));
                return true;
            case M_SLEEP:
                t.autoSleep = !t.autoSleep;
                sp.edit().putBoolean("autoSleep", t.autoSleep).commit();
                if (!t.autoSleep) t.userWoke();
                applyScreen();
                toast(t.autoSleep ? App.s(R.string.power_save_on, Fields.dist((float) t.sleepMin()), (int) t.wakeBefore())
                                  : App.s(R.string.power_save_off));
                return true;
            case M_SENTRY:
                startActivity(new Intent(this, SentryActivity.class));
                return true;
            case M_CENTER: {
                final int[] vals = {0, 10, 20, 30, 60, 120};
                String[] names = {App.s(R.string.auto_center_off), "10 s", "20 s", "30 s", "1 min", "2 min"};
                int sel = 0;
                for (int k = 0; k < vals.length; k++) if (vals[k] == map.autoCenterS) sel = k;
                new AlertDialog.Builder(this)
                    .setTitle(App.s(R.string.auto_center_title))
                    .setSingleChoiceItems(names, sel, new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) {
                            map.autoCenterS = vals[w];
                            map.lastTouch = System.currentTimeMillis();
                            sp.edit().putInt("autoCenter", vals[w]).commit();
                            map.invalidate();
                            d.dismiss();
                        }
                    })
                    .show();
                return true;
            }
            case M_QUEST:
                t.questsOn = !t.questsOn;
                sp.edit().putBoolean("quests", t.questsOn).commit();
                map.invalidate();
                toast(t.questsOn ? App.s(R.string.tasks_on) + (t.qp != null ? App.s(R.string.tasks_left, t.questsLeft()) : App.s(R.string.tasks_none))
                                 : App.s(R.string.tasks_off));
                return true;
            case M_VOICE:
                t.voice.enabled = !t.voice.enabled;
                sp.edit().putBoolean("voice", t.voice.enabled).commit();
                toast(App.s(t.voice.enabled ? R.string.voice_on : R.string.voice_off));
                return true;
            case M_ROT:
                map.autoRotate = !map.autoRotate;
                sp.edit().putBoolean("autoRotate", map.autoRotate).commit();
                map.invalidate();
                toast(App.s(map.autoRotate ? R.string.rotation_on : R.string.rotation_off));
                return true;
            case M_AZOOM:
                map.autoZoom = !map.autoZoom;
                sp.edit().putBoolean("autoZoom", map.autoZoom).commit();
                map.invalidate();
                toast(map.autoZoom ? App.s(R.string.auto_zoom_on, (int) t.nearM()) : App.s(R.string.auto_zoom_off));
                return true;
            case M_OLDBAT:
                t.oldBattery = !t.oldBattery;
                sp.edit().putBoolean("oldBat", t.oldBattery).commit();
                toast(App.s(t.oldBattery ? R.string.old_battery_on : R.string.old_battery_off));
                return true;
            case M_WIGLE:
                t.setWigleEnabled(!t.wigle.enabled);
                toast(App.s(t.wigle.enabled ? R.string.wigle_on : R.string.wigle_off));
                return true;
            case M_EXIT: rideDialog(true); return true;
        }
        return super.onOptionsItemSelected(item);
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (photo != null && photo.isOpen()) {
            if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
                    || code == KeyEvent.KEYCODE_CAMERA || code == KeyEvent.KEYCODE_DPAD_CENTER) { shootPhoto(false); return true; }
            if (code == KeyEvent.KEYCODE_BACK) { closeCamera(); return true; }
        }
        if (!full && code == KeyEvent.KEYCODE_VOLUME_UP) { map.zoomBy(1); return true; }
        if (!full && code == KeyEvent.KEYCODE_VOLUME_DOWN) { map.zoomBy(-1); return true; }
        if (code == KeyEvent.KEYCODE_BACK && t.state != Tracker.IDLE) {
            moveTaskToBack(true);
            toast(App.s(R.string.recording_in_background));
            return true;
        }
        return super.onKeyDown(code, e);
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
}
