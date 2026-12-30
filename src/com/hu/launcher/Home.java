package com.hu.launcher;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Paint;
import android.util.TypedValue;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputFilter;
import android.text.InputType;
import android.service.notification.NotificationListenerService;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextClock;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.List;

/** Home screen: giant clock, music card, a dock of pinned apps, and the full-screen app drawer. */
public class Home extends Activity implements MediaListener.Listener, Apps.Listener, MusicCard.Host,
        Odometer.Listener {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Apps apps;
    private MusicCard music;
    private ImageView backdrop;
    private LinearLayout dock;
    private View allAppsBtn;
    private FrameLayout drawer;
    private TextView drawerCount, homeKm, drawerKm;
    private LinearLayout clockCol;
    private View clockSide;      // left half of a wide landscape screen, else null
    private FitClock clockTime;
    private TextClock clockAmPm;
    private AppPager pager;
    private Dialog dialog;
    private SharedPreferences prefs;
    private boolean onboardShown;
    private int accent = Ui.SPOTIFY;
    private NightScreen night;
    private View page, scrim;
    private boolean hasCustomBg;
    private boolean resumed;
    private long lastTouchAt;
    private static final long DRAWER_IDLE_MS = 20_000;
    /** Set by the Night screen settings "Try it now" button: show it as soon as home is back. */
    static boolean nightPreview;

    private final Runnable reloadApps = () -> apps.reload();
    private final Runnable nightTimer = this::nightTick;
    private final Runnable onboardStep = this::onboard;
    private final BroadcastReceiver packages = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            handler.removeCallbacks(reloadApps);
            handler.postDelayed(reloadApps, 400);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Ui.init(this);
        prefs = getSharedPreferences("home", MODE_PRIVATE);
        apps = new Apps(this, AppPager.iconPx(this), this);
        setContentView(build());
        apps.reload();

        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_PACKAGE_ADDED);
        f.addAction(Intent.ACTION_PACKAGE_REMOVED);
        f.addAction(Intent.ACTION_PACKAGE_CHANGED);
        f.addAction(Intent.ACTION_PACKAGE_REPLACED);
        f.addDataScheme("package");
        registerReceiver(packages, f);
        Apps.BG.execute(() -> Firewall.ensure(this)); // home starts at boot: bring the firewall up
        SpotifyKeeper.ensure(this);
        Odometer.ensure(this);
        if (!PcLink.running() && PcLink.resumeAfterInstall(this)) PcLink.start(this); // updated over the link

        if (MediaListener.hasAccess(this)) {
            try { NotificationListenerService.requestRebind(MediaListener.component(this)); }
            catch (RuntimeException | LinkageError ignored) { }
        }
    }

    @Override protected void onDestroy() {
        unregisterReceiver(packages);
        super.onDestroy();
    }

    @Override protected void onResume() {
        super.onResume();
        MediaListener.listener = this;
        music.start();
        Odometer.listener = this;
        Odometer.ensure(this);
        onDistanceChanged();
        Keeper.homeResumed(this);
        Updater.maybeCheck(this); // once a day at most, background thread
        if (!onboardShown) {
            handler.removeCallbacks(onboardStep);
            handler.postDelayed(onboardStep, 600);
        }
        resumed = true;
        if (nightPreview) {
            nightPreview = false;
            handler.postDelayed(this::showNight, 300);
        } else {
            scheduleNight();
        }
    }

    @Override public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        Keeper.touched();
        lastTouchAt = android.os.SystemClock.uptimeMillis();
        int a = ev.getActionMasked();
        if (a == android.view.MotionEvent.ACTION_DOWN || a == android.view.MotionEvent.ACTION_UP) scheduleNight();
        if (night.showing()) return super.dispatchTouchEvent(ev); // its buttons work, a tap elsewhere wakes
        if (swipeUp(ev)) return true;
        return super.dispatchTouchEvent(ev);
    }

    @Override protected void onPause() {
        resumed = false;
        handler.removeCallbacks(nightTimer);
        hideNight();
        Keeper.homePaused();
        MediaListener.listener = null;
        Odometer.listener = null;
        music.stop();
        super.onPause();
    }

    @Override protected void onStop() {
        super.onStop();
        // Coming back home should land on the home page, not the drawer.
        hideDrawer(false);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (dialog != null) dialog.dismiss();
        hideDrawer(true);
    }

    @Override public void onBackPressed() {
        if (drawer.getVisibility() == View.VISIBLE) hideDrawer(true);
        // A launcher never finishes on back.
    }

    @Override public void onMediaChanged() {
        if (night.showing()) night.refresh();
        else music.refresh();
    }

    // ---- Distance ------------------------------------------------------------------------------

    @Override public void onDistanceChanged() {
        int shown = Odometer.enabled(this) ? View.VISIBLE : View.GONE;
        String s = Odometer.text(this);
        // Dimmed while it can't count (location not allowed, or GPS off); a tap fixes that.
        int color = Odometer.allowed(this) && Odometer.gpsOn(this) ? Ui.TEXT : Ui.TEXT_3;
        for (TextView t : new TextView[]{homeKm, drawerKm}) {
            t.setVisibility(shown);
            t.setText(s);
            t.setTextColor(color);
        }
    }

    private TextView buildKm() {
        TextView t = Ui.line(this, 22, Ui.TEXT, Ui.MEDIUM);
        t.setPadding(Ui.dp(12), Ui.dp(6), Ui.dp(12), Ui.dp(6));
        t.setOnClickListener(v -> onKmTap());
        return t;
    }

    /** Only does something while the reading can't count: asks for GPS or opens its setting. */
    private void onKmTap() {
        if (!Odometer.allowed(this)) {
            // After "Don't ask again" the dialog no longer appears: send the user to App info instead.
            if (prefs.getBoolean("gpsAsked", false)
                    && !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION)) {
                Toast.makeText(this, "Open Permissions → Location", Toast.LENGTH_LONG).show();
                appInfo(this, getPackageName());
                return;
            }
            prefs.edit().putBoolean("gpsAsked", true).apply();
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, 2);
        } else if (!Odometer.gpsOn(this)) {
            try { startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)); }
            catch (RuntimeException e) { Toast.makeText(this, "Location settings are hidden on this unit", Toast.LENGTH_LONG).show(); }
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        Odometer.ensure(this);
        onDistanceChanged();
    }

    private void distanceMenu() {
        if (!Odometer.enabled(this)) {
            dialog = BigMenu.show(this, "Distance counter is off",
                    "Shows the distance driven above the clock and in All apps, counted by GPS.",
                    new String[]{"Turn on", "Cancel"}, idx -> {
                        if (idx != 0) return;
                        Odometer.setEnabled(this, true);
                        if (!Odometer.allowed(this) || !Odometer.gpsOn(this)) onKmTap();
                    });
            return;
        }
        final long from = Odometer.countdownFrom(this);
        final boolean miles = Odometer.miles(this);
        String msg = "Now " + Odometer.text(this) + (from > 0
                ? ", counting down from " + from + " " + Odometer.unit(this) + "." : ", counting up.");
        String reset = from > 0 ? "Reset to " + from : "Reset to 0";
        String units = miles ? "Use KM" : "Use miles";
        String[] items = from > 0
                ? new String[]{reset, "Change countdown", "Count up instead", units, "Turn off", "Cancel"}
                : new String[]{reset, "Count down instead", units, "Turn off", "Cancel"};
        dialog = BigMenu.show(this, "Distance", msg, items, idx -> {
            String pick = items[idx];
            if (pick.equals(reset)) Odometer.reset(this);
            else if (pick.equals("Count up instead")) Odometer.countUp(this);
            else if (pick.equals(units)) Odometer.setMiles(this, !miles);
            else if (pick.equals("Turn off")) Odometer.setEnabled(this, false);
            else if (!pick.equals("Cancel")) countdownDialog(from > 0 ? from : miles ? 3000 : 5000);
        });
    }

    /** Asks for the countdown's starting value. At the top of the screen, clear of the keyboard. */
    private void countdownDialog(long suggested) {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        input.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.setText(String.valueOf(suggested));
        input.setSelectAllOnFocus(true);
        input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 26);
        AlertDialog d = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Count down from (" + Odometer.unit(this) + ")")
                .setView(input)
                .setPositiveButton("Start", null)
                .setNegativeButton("Cancel", null)
                .create();
        Runnable start = () -> {
            int value;
            try { value = Integer.parseInt(input.getText().toString()); }
            catch (NumberFormatException e) { value = 0; }
            if (value <= 0) {
                Toast.makeText(this, "Enter a distance above 0", Toast.LENGTH_SHORT).show();
                return;
            }
            Odometer.startCountdown(this, value);
            d.dismiss();
        };
        input.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            start.run();
            return true;
        });
        d.getWindow().setGravity(Gravity.TOP);
        d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        d.show();
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> start.run()); // stays open on bad input
        for (int which : new int[]{AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE}) {
            Button b = d.getButton(which); // big enough to hit in a car
            b.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 22);
            b.setMinHeight(Ui.dp(64));
            b.setMinWidth(Ui.dp(140));
        }
        input.requestFocus();
        dialog = d;
    }

    // ---- Night screen ------------------------------------------------------------------------

    /** Re-arms the one timer: 5 s of no touches inside the night window, else wake at its start. */
    private void scheduleNight() {
        handler.removeCallbacks(nightTimer);
        if (!resumed || !NightScreen.enabled(this)) return;
        long delay;
        if (night.showing()) delay = NightScreen.msUntil(NightScreen.end(this));
        else if (NightScreen.inWindow(this)) delay = NightScreen.IDLE_MS;
        else delay = NightScreen.msUntil(NightScreen.start(this));
        handler.postDelayed(nightTimer, Math.min(delay, 30 * 60_000L)); // re-check at least every 30 min (clock changes)
    }

    private void nightTick() {
        if (!resumed || !NightScreen.enabled(this)) { hideNight(); return; }
        boolean in = NightScreen.inWindow(this);
        if (night.showing()) {
            if (!in) hideNight();
        } else if (in) {
            if (dialog != null && dialog.isShowing()) { handler.postDelayed(nightTimer, NightScreen.IDLE_MS); return; }
            // Browsing the drawer: give it longer before going dark.
            long idle = android.os.SystemClock.uptimeMillis() - lastTouchAt;
            if (drawer.getVisibility() == View.VISIBLE && idle < DRAWER_IDLE_MS) {
                handler.postDelayed(nightTimer, DRAWER_IDLE_MS - idle);
                return;
            }
            showNight();
            return;
        }
        scheduleNight();
    }

    private void showNight() {
        if (night.showing() || !resumed) return;
        if (dialog != null && dialog.isShowing()) dialog.dismiss();
        hideDrawer(false);
        music.stop(); // no per-second progress redraws under the black
        night.applyDim();
        night.refresh();
        night.root.setAlpha(0f);
        night.root.setVisibility(View.VISIBLE);
        // Hide the status bar and dim the nav bar icons (hiding the nav bar would eat the wake tap).
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_LOW_PROFILE);
        setNightBacklight(true);
        night.root.animate().alpha(1f).setDuration(700).withEndAction(() -> {
            if (!night.showing()) return;
            page.setVisibility(View.INVISIBLE);
            backdrop.setVisibility(View.INVISIBLE);
            scrim.setVisibility(View.INVISIBLE);
        }).start();
        Keeper.setQuiet(true); // no App-info force stops flashing up in the dark
        scheduleNight();
    }

    private void hideNight() {
        if (!night.showing()) return;
        night.root.animate().cancel();
        night.root.setVisibility(View.GONE);
        getWindow().getDecorView().setSystemUiVisibility(0);
        setNightBacklight(false);
        page.setVisibility(View.VISIBLE);
        backdrop.setVisibility(View.VISIBLE);
        scrim.setVisibility(View.VISIBLE);
        Keeper.setQuiet(false);
        if (resumed) music.start();
        scheduleNight();
    }

    /**
     * Lowest backlight for this window only, while the night screen is up: an LCD's black glows with
     * the backlight. 1%, not 0, which can switch some panels off. Units may ignore it.
     */
    private void setNightBacklight(boolean low) {
        android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = low ? 0.01f : android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(lp);
    }

    @Override public void onArtChanged(Bitmap blurred, int accent) {
        this.accent = accent;
        allAppsBtn.setBackground(Ui.button(accent, 28));
        if (hasCustomBg) return;   // custom photo stays put; only the accent follows the music
        if (blurred == null) {
            backdrop.animate().alpha(0f).setDuration(300).start();
        } else {
            backdrop.setImageBitmap(blurred);
            backdrop.animate().alpha(1f).setDuration(300).start();
        }
    }

    // ---- Custom background photo ----------------------------------------------------------------

    static final int REQ_PICK_BG = 7001, REQ_PICK_HALF = 7002;

    private File bgFile() { return new File(getFilesDir(), "background.jpg"); }

    /** Shows the user's photo as a sharp, always-on backdrop when set; otherwise the music-art behaviour. */
    private void refreshBackground() {
        File f = bgFile();
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        Bitmap bm = f.exists() ? decodeScaled(f.getPath(), dm.widthPixels, dm.heightPixels) : null;
        if (bm != null) {
            hasCustomBg = true;
            backdrop.setImageBitmap(bm);
            backdrop.setAlpha(1f);
            // Lighter scrim so the photo reads clearly while the clock text stays legible.
            scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{0x40000000, 0x8C000000}));
        } else {
            hasCustomBg = false;
            backdrop.setImageDrawable(null);
            backdrop.setAlpha(0f);
            scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{0x99000000, 0xD9000000}));
        }
        applySplit();
    }

    /** Decodes a file downsampled to about the screen size, to fill it sharply without wasting memory. */
    private static Bitmap decodeScaled(String path, int reqW, int reqH) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, o);
            int s = 1;
            while (reqW > 0 && reqH > 0 && (o.outWidth / (s * 2)) >= reqW && (o.outHeight / (s * 2)) >= reqH) s *= 2;
            BitmapFactory.Options d = new BitmapFactory.Options();
            d.inSampleSize = s;
            return BitmapFactory.decodeFile(path, d);
        } catch (Throwable t) { return null; }
    }

    /** Copies the picked image into the app's own storage and applies it immediately. */
    private void applyBackground(Uri src) {
        try (InputStream in = getContentResolver().openInputStream(src);
             FileOutputStream out = new FileOutputStream(bgFile())) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
            refreshBackground();
            Toast.makeText(this, "Background set", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "Couldn't set that image", Toast.LENGTH_SHORT).show();
        }
    }

    private void removeBackground() {
        File f = bgFile();
        if (f.exists()) f.delete();
        refreshBackground();
        Toast.makeText(this, "Background removed", Toast.LENGTH_SHORT).show();
    }

    /** Opens the system image picker, or the app's own Files screen if the unit has none. */
    private void pickBackground() { pickImage(REQ_PICK_BG); }

    private void pickImage(int req) {
        Intent pick = new Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE);
        if (pick.resolveActivity(getPackageManager()) != null) {
            startActivityForResult(Intent.createChooser(pick, "Pick a photo"), req);
        } else {
            startActivityForResult(new Intent(this, Files.class).putExtra("pick", true), req);
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if ((req != REQ_PICK_BG && req != REQ_PICK_HALF) || res != RESULT_OK || data == null) return;
        String path = data.getStringExtra("path");            // from the app's own Files screen
        Uri src = path != null ? Uri.fromFile(new File(path)) : data.getData(); // else the system picker
        if (src == null) return;
        if (req == REQ_PICK_HALF) loadHalf(src);
        else applyBackground(src);
    }

    // ---- Half-black photo (Tools): any photo on the left half, plain black behind the music card --

    private void loadHalf(Uri src) {
        Toast.makeText(this, "Opening photo\u2026", Toast.LENGTH_SHORT).show();
        Apps.BG.execute(() -> {
            File tmp = new File(getCacheDir(), "half_src");
            Bitmap b = null;
            int rot = 0;
            try (InputStream in = getContentResolver().openInputStream(src);
                 FileOutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.flush();
                rot = HalfEditor.rotation(tmp);
                b = HalfEditor.load(tmp);
            } catch (Exception ignored) { }
            tmp.delete();
            final Bitmap photo = b;
            final int turn = rot;
            handler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (photo == null) Toast.makeText(this, "Couldn't open that photo", Toast.LENGTH_SHORT).show();
                else dialog = HalfEditor.show(this, photo, turn, this::saveHalf);
            });
        });
    }

    private void saveHalf(HalfEditor.PhotoView view) {
        // The backdrop's real size: some units report a smaller screen (720 px high, but "670").
        final int sw = backdrop.getWidth(), sh = backdrop.getHeight();
        Apps.BG.execute(() -> {
            boolean ok = view.write(bgFile(), sw, sh);
            handler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (ok) { refreshBackground(); hideDrawer(true); }
                Toast.makeText(this, ok ? "Background set" : "Couldn't save that photo", Toast.LENGTH_SHORT).show();
            });
        });
    }

    @Override public void onAppsChanged() {
        pager.setApps(apps.all());
        drawerCount.setText(apps.all().size() + " apps");
        buildDock();
    }

    // ---- Layout ----------------------------------------------------------------------------

    private View build() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Ui.BG);

        backdrop = new ImageView(this);
        backdrop.setScaleType(ImageView.ScaleType.CENTER_CROP);
        backdrop.setAlpha(0f);
        root.addView(backdrop, new FrameLayout.LayoutParams(-1, -1));
        scrim = new View(this);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x99000000, 0xD9000000}));
        root.addView(scrim, new FrameLayout.LayoutParams(-1, -1));
        refreshBackground();   // if a custom photo is set, show it now: sharp and always on

        // Sizes follow the screen: head units range from 800×480 to 1920×720 and portrait 10".
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        float wDp = dm.widthPixels / dm.density, hDp = dm.heightPixels / dm.density;
        boolean portrait = hDp > wDp * 1.1f;
        boolean shortScreen = hDp < 480;
        int padV = shortScreen ? 12 : 20, dockDp = shortScreen ? 84 : 100, gap = shortScreen ? 12 : 16;

        LinearLayout page = new LinearLayout(this);
        this.page = page;
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(Ui.dp(24), Ui.dp(padV), Ui.dp(24), Ui.dp(padV));

        // Space the music card gets (status bar ~24dp), used to scale its buttons and art.
        float topH = hDp - 24 - 2 * padV - dockDp - gap;
        float cardW, cardH;
        LinearLayout top = new LinearLayout(this);
        if (portrait) {
            top.setOrientation(LinearLayout.VERTICAL);
            cardW = wDp - 48;
            cardH = topH * 0.62f;
        } else {
            top.setOrientation(LinearLayout.HORIZONTAL);
            cardW = (wDp - 48 - 24) * 0.56f;
            cardH = topH;
        }
        // 1.0 = full size; never below 0.72 so buttons stay large enough to hit while driving.
        float k = Math.max(0.72f, Math.min(1f, Math.min((cardW - 44) / 384f, (cardH - 36) / 330f)));
        music = new MusicCard(this, this, k);
        if (portrait) {
            top.addView(buildClockColumn(), new LinearLayout.LayoutParams(-1, 0, 0.38f));
            LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(-1, 0, 0.62f);
            ml.topMargin = Ui.dp(16);
            top.addView(music.root, ml);
        } else {
            View side = buildClockColumn();
            top.addView(side, new LinearLayout.LayoutParams(0, -1, 0.44f));
            LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(0, -1, 0.56f);
            ml.leftMargin = Ui.dp(24);
            top.addView(music.root, ml);
            // Only on wide screens, where the card keeps full-size buttons at either width.
            if (wDp >= 1200) { clockSide = side; applySplit(); }
        }
        page.addView(top, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout dockRow = new LinearLayout(this);
        dockRow.setOrientation(LinearLayout.HORIZONTAL);
        dock = new LinearLayout(this);
        dock.setOrientation(LinearLayout.HORIZONTAL);
        dock.setGravity(Gravity.CENTER_VERTICAL);
        dock.setBackground(Ui.round(Ui.CARD, 28));
        dock.setPadding(Ui.dp(8), 0, Ui.dp(8), 0);
        dockRow.addView(dock, new LinearLayout.LayoutParams(0, -1, 1));
        LinearLayout all = Ui.pill(this, R.drawable.ic_apps, "All apps", accent, 0xFF000000, 22);
        all.setOnClickListener(v -> showDrawer());
        allAppsBtn = all;
        LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(Ui.dp(220), -1);
        al.leftMargin = Ui.dp(16);
        dockRow.addView(all, al);
        LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(-1, Ui.dp(dockDp));
        dl.topMargin = Ui.dp(gap);
        page.addView(dockRow, dl);

        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        root.addView(buildDrawer(), new FrameLayout.LayoutParams(-1, -1));
        night = new NightScreen(this, this::hideNight);
        root.addView(night.root, new FrameLayout.LayoutParams(-1, -1));
        return root;
    }

    /**
     * With a custom photo the screen splits exactly in the middle, so a half-screen photo is not
     * covered by the music card and the clock can reach the photo's edge. Otherwise 44/56.
     */
    private void applySplit() {
        if (clockSide == null) return;
        float left = hasCustomBg ? 0.5f : 0.44f;
        LinearLayout.LayoutParams a = (LinearLayout.LayoutParams) clockSide.getLayoutParams();
        LinearLayout.LayoutParams b = (LinearLayout.LayoutParams) music.root.getLayoutParams();
        a.weight = left;
        b.weight = 1f - left;
        clockSide.setLayoutParams(a);
        music.root.setLayoutParams(b);
    }

    /** The distance reading (when on) in the top left corner, the clock in the room below it. */
    private View buildClockColumn() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        homeKm = buildKm();
        homeKm.setPadding(Ui.dp(14), 0, Ui.dp(12), Ui.dp(6));
        col.addView(homeKm, Ui.lp(-2, -2));
        col.addView(buildClock(), new LinearLayout.LayoutParams(-1, 0, 1));
        return col;
    }

    private View buildClock() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_VERTICAL);
        col.setPadding(Ui.dp(8), 0, 0, Ui.dp(8));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.BOTTOM);
        FitClock time = new FitClock(this, 200, android.text.format.DateFormat.is24HourFormat(this) ? 0 : 56); // 56dp: AM/PM label (~36dp) plus its 10dp margin and a little air
        time.setFormat12Hour("h:mm");
        time.setFormat24Hour("HH:mm");
        time.setTextColor(Ui.TEXT);
        time.setTypeface(Ui.LIGHT);
        time.setIncludeFontPadding(false);
        time.setLetterSpacing(-0.03f);
        time.setSingleLine(true);
        row.addView(time);
        TextClock ampm = new TextClock(this);
        ampm.setFormat12Hour("a");
        ampm.setFormat24Hour("");
        ampm.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 30);
        ampm.setTextColor(Ui.TEXT_2);
        ampm.setTypeface(Ui.REGULAR);
        ampm.setIncludeFontPadding(false);
        ampm.setSingleLine(true);
        LinearLayout.LayoutParams apl = Ui.lp(-2, -2);
        apl.leftMargin = Ui.dp(10);
        apl.bottomMargin = Ui.dp(22);
        row.addView(ampm, apl);
        col.addView(row, Ui.lp(-2, -2)); // wraps, so the column's gravity can place it

        TextClock date = new FitClock(this, 28, 12, null, 0); // shrinks rather than cut "Wednesday, 24 September"
        date.setFormat12Hour("EEEE, d MMMM");
        date.setFormat24Hour("EEEE, d MMMM");
        date.setSingleLine(true);
        date.setTextColor(Ui.TEXT_2);
        date.setTypeface(Ui.REGULAR);
        LinearLayout.LayoutParams dlp = Ui.lp(-2, -2);
        dlp.topMargin = Ui.dp(10);
        dlp.leftMargin = Ui.dp(6);
        col.addView(date, dlp);
        clockCol = col;
        clockTime = time;
        clockAmPm = ampm;
        applyClock();
        return col;
    }

    // ---- Clock position and size (Tools > Clock position) --------------------------------------

    private static final String[] CLOCK_POS = {"Top left", "Top center", "Top right",
            "Middle left", "Middle center", "Middle right", "Bottom left", "Bottom center", "Bottom right"};
    private static final int CLOCK_POS_DEFAULT = 3; // middle left
    private static final String[] CLOCK_SIZE = {"Large", "Medium", "Small"};
    private static final float[] CLOCK_SCALE = {1f, 0.72f, 0.5f};

    private int clockPos() { return Math.max(0, Math.min(CLOCK_POS.length - 1, prefs.getInt("clock_pos", CLOCK_POS_DEFAULT))); }

    private int clockSize() { return Math.max(0, Math.min(CLOCK_SIZE.length - 1, prefs.getInt("clock_size", 0))); }

    private void applyClock() {
        int pos = clockPos();
        float scale = CLOCK_SCALE[clockSize()];
        int[] v = {Gravity.TOP, Gravity.CENTER_VERTICAL, Gravity.BOTTOM};
        int[] h = {Gravity.LEFT, Gravity.CENTER_HORIZONTAL, Gravity.RIGHT};
        clockCol.setGravity(v[pos / 3] | h[pos % 3]);
        clockTime.setScale(scale);
        clockAmPm.setTextSize(TypedValue.COMPLEX_UNIT_DIP, Math.max(20, 30 * scale));
        LinearLayout.LayoutParams apl = (LinearLayout.LayoutParams) clockAmPm.getLayoutParams();
        apl.bottomMargin = Ui.dp(22 * scale); // keeps AM/PM on the digits' baseline
        clockAmPm.setLayoutParams(apl);
    }

    private void clockMenu() {
        final int n = CLOCK_POS.length;
        String[] items = new String[n + 2];
        for (int i = 0; i < n; i++) items[i] = (i == clockPos() ? "\u2713 " : "") + CLOCK_POS[i];
        items[n] = "Size: " + CLOCK_SIZE[clockSize()];
        items[n + 1] = "Close";
        dialog = BigMenu.show(this, "Clock position", null, items, idx -> {
            if (idx < n) {
                prefs.edit().putInt("clock_pos", idx).apply();
                applyClock();
                hideDrawer(true); // show the result
            } else if (idx == n) {
                clockSizeMenu();
            }
        });
    }

    private void clockSizeMenu() {
        final int n = CLOCK_SIZE.length;
        String[] items = new String[n + 1];
        for (int i = 0; i < n; i++) items[i] = (i == clockSize() ? "\u2713 " : "") + CLOCK_SIZE[i];
        items[n] = "Close";
        dialog = BigMenu.show(this, "Clock size", null, items, idx -> {
            if (idx >= n) return;
            prefs.edit().putInt("clock_size", idx).apply();
            applyClock();
            hideDrawer(true); // show the result
        });
    }

    /**
     * TextClock that shrinks its font to fit: the width (for "00:00" plus AM/PM room, or for its
     * own text when probe is null, e.g. the date) and a share of the height it is given.
     */
    static final class FitClock extends TextClock {
        private final float max, reserve, heightShare;
        private final String probeText;
        private float scale = 1f;
        private final Paint probe = new Paint(Paint.ANTI_ALIAS_FLAG);

        FitClock(Context c, float maxDp, float reserveDp) { this(c, maxDp, reserveDp, "88:88", 0.62f); } // widest digits: 10:xx and 20:xx must fit too

        FitClock(Context c, float maxDp, float reserveDp, String probeText, float heightShare) {
            super(c);
            max = Ui.dp(maxDp);
            reserve = Ui.dp(reserveDp);
            this.probeText = probeText;
            this.heightShare = heightShare;
            setTextSize(TypedValue.COMPLEX_UNIT_PX, max);
        }

        /** Shrinks the fitted size by this factor (1 = as large as fits). */
        void setScale(float s) { scale = s; requestLayout(); }

        @Override protected void onMeasure(int w, int h) {
            int avail = MeasureSpec.getSize(w);
            float size = max;
            if (MeasureSpec.getMode(w) != MeasureSpec.UNSPECIFIED && avail > 0) {
                probe.setTypeface(getTypeface());
                probe.setLetterSpacing(getLetterSpacing());
                probe.setTextSize(max);
                // Reserve is real pixels (the AM/PM label), so the font shrinks to fit the room left after it.
                float textW = probe.measureText(String.valueOf(getText()));
                if (probeText != null) textW = Math.max(textW, probe.measureText(probeText));
                float room = avail - reserve - getPaddingLeft() - getPaddingRight();
                if (textW > room) size = max * Math.max(room, 1f) / textW;
            }
            int hAvail = MeasureSpec.getSize(h);
            if (heightShare > 0 && MeasureSpec.getMode(h) != MeasureSpec.UNSPECIFIED && hAvail > 0) {
                size = Math.min(size, hAvail * heightShare / 1.18f); // ~1.18 = line height / font size
            }
            size *= scale;
            if (Math.abs(size - getTextSize()) > 0.5f) setTextSize(TypedValue.COMPLEX_UNIT_PX, size);
            super.onMeasure(w, h);
        }
    }

    private void buildDock() {
        dock.removeAllViews();
        int added = 0;
        for (String key : apps.pins()) {
            final Apps.App a = apps.find(key);
            if (a == null) continue;
            LinearLayout tile = new LinearLayout(this);
            tile.setOrientation(LinearLayout.VERTICAL);
            tile.setGravity(Gravity.CENTER);
            tile.setBackground(Ui.button(0x00000000, 22));
            ImageView i = new ImageView(this);
            i.setImageBitmap(a.icon);
            tile.addView(i, Ui.lp(Ui.dp(54), Ui.dp(54)));
            TextView t = Ui.line(this, 14, Ui.TEXT_2, Ui.REGULAR);
            t.setText(a.label);
            t.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams tl = Ui.lp(-1, -2);
            tl.topMargin = Ui.dp(4);
            tile.addView(t, tl);
            tile.setOnClickListener(v -> launch(a));
            tile.setOnLongClickListener(v -> { appMenu(a); return true; });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, Ui.dp(88), 1);
            lp.leftMargin = lp.rightMargin = Ui.dp(4);
            dock.addView(tile, lp);
            added++;
        }
        if (added == 0) {
            TextView hint = Ui.text(this, 18, Ui.TEXT_3, Ui.REGULAR);
            hint.setText("Long-press any app in All apps to pin it here");
            hint.setGravity(Gravity.CENTER);
            dock.addView(hint, new LinearLayout.LayoutParams(0, -2, 1));
        }
    }

    // ---- Drawer ----------------------------------------------------------------------------

    private View buildDrawer() {
        drawer = new FrameLayout(this);
        drawer.setBackgroundColor(0xF50B0D12);
        drawer.setClickable(true);
        drawer.setVisibility(View.GONE);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(Ui.dp(24), Ui.dp(8), Ui.dp(12), 0);

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = Ui.text(this, 28, Ui.TEXT, Ui.MEDIUM);
        title.setText("All apps");
        header.addView(title);
        drawerCount = Ui.text(this, 18, Ui.TEXT_3, Ui.REGULAR);
        LinearLayout.LayoutParams cl = Ui.lp(-2, -2);
        cl.leftMargin = Ui.dp(16);
        header.addView(drawerCount, cl);
        header.addView(Ui.space(this), new LinearLayout.LayoutParams(0, 1, 1));
        drawerKm = buildKm();
        LinearLayout.LayoutParams ol = Ui.lp(-2, -2);
        ol.rightMargin = Ui.dp(8);
        header.addView(drawerKm, ol);
        LinearLayout files = Ui.pill(this, R.drawable.ic_folder, "Files", Ui.RAISED, Ui.TEXT, 20);
        files.setOnClickListener(v -> startActivity(new Intent(this, Files.class)));
        header.addView(files, Ui.lp(-2, Ui.dp(62)));
        LinearLayout tools = Ui.pill(this, R.drawable.ic_sweep, "Tools", Ui.RAISED, Ui.TEXT, 20);
        tools.setOnClickListener(v -> toolsMenu());
        LinearLayout.LayoutParams dbl = Ui.lp(-2, Ui.dp(62));
        dbl.leftMargin = Ui.dp(12);
        header.addView(tools, dbl);
        ImageView close = Ui.roundIconButton(this, R.drawable.ic_close, Ui.RAISED, Ui.TEXT, 30, 62);
        close.setContentDescription("Close");
        close.setOnClickListener(v -> hideDrawer(true));
        LinearLayout.LayoutParams xl = Ui.lp(Ui.dp(62), Ui.dp(62));
        xl.leftMargin = Ui.dp(16);
        xl.rightMargin = Ui.dp(12);
        header.addView(close, xl);
        col.addView(header, Ui.lp(-1, Ui.dp(70)));

        pager = new AppPager(this, new AppPager.Host() {
            @Override public void onAppClick(Apps.App a) { launch(a); }
            @Override public void onAppLongClick(Apps.App a) { appMenu(a); }
            @Override public void onSwipeDown() { hideDrawer(true); }
        });
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(-1, 0, 1);
        pl.topMargin = Ui.dp(2);
        pl.rightMargin = Ui.dp(12);
        pl.bottomMargin = Ui.dp(2);
        col.addView(pager, pl);
        drawer.addView(col, new FrameLayout.LayoutParams(-1, -1));
        return drawer;
    }

    private void showDrawer() {
        if (drawer.getVisibility() == View.VISIBLE) return;
        pager.reset();
        drawer.setVisibility(View.VISIBLE);
        drawer.setAlpha(0f);
        drawer.setTranslationY(Ui.dp(40));
        drawer.animate().alpha(1f).translationY(0).setDuration(170).withLayer().start();
    }

    private void hideDrawer(boolean animate) {
        if (drawer.getVisibility() != View.VISIBLE) return;
        drawer.animate().cancel();
        if (!animate) { drawer.setVisibility(View.GONE); return; }
        drawer.animate().alpha(0f).translationY(Ui.dp(40)).setDuration(140).withLayer()
                .withEndAction(() -> drawer.setVisibility(View.GONE)).start();
    }

    // ---- Swipe up on home opens the drawer ---------------------------------------------------
    private float swipeX, swipeY;
    private boolean swipeOpened;

    /** Watches every touch on home (even ones starting on a button) for a clear upward swipe. */
    private boolean swipeUp(android.view.MotionEvent ev) {
        if (drawer.getVisibility() == View.VISIBLE || (dialog != null && dialog.isShowing())) return false;
        switch (ev.getActionMasked()) {
            case android.view.MotionEvent.ACTION_DOWN:
                swipeX = ev.getX();
                swipeY = ev.getY();
                swipeOpened = false;
                return false;
            case android.view.MotionEvent.ACTION_MOVE:
                if (swipeOpened) return true;
                float dy = swipeY - ev.getY(), dx = Math.abs(ev.getX() - swipeX);
                if (dy > Ui.dp(70) && dy > dx * 1.5f) {
                    swipeOpened = true;
                    android.view.MotionEvent cancel = android.view.MotionEvent.obtain(ev);
                    cancel.setAction(android.view.MotionEvent.ACTION_CANCEL); // the button under the finger lets go
                    super.dispatchTouchEvent(cancel);
                    cancel.recycle();
                    showDrawer();
                    return true;
                }
                return false;
            default:
                return swipeOpened;
        }
    }

    // ---- Actions ---------------------------------------------------------------------------

    private void launch(Apps.App a) {
        Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(a.cn)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        String pkg = a.cn.getPackageName();
        Bundle window = null;
        if (onCard(pkg)) {
            window = cardWindow();
        } else if (canWindow() && prefs.contains("card:" + pkg)) {
            // It was in the small window before, and Android would reopen it there.
            window = android.app.ActivityOptions.makeBasic().toBundle();
            window.putInt("android.activity.windowingMode", 1); // WINDOWING_MODE_FULLSCREEN
        }
        try {
            startActivity(i, window);
        } catch (RuntimeException e) {
            if (window != null) { // the unit refused the small window: open it normally
                try { startActivity(i); return; } catch (RuntimeException ignored) { }
            }
            Toast.makeText(this, "Can't open " + a.label, Toast.LENGTH_SHORT).show();
        }
    }

    // ---- Apps that open in a window over the music card -----------------------------------------

    /** Needs Android's freeform windows (a global setting, read at boot) and a wide screen. */
    private boolean canWindow() {
        return clockSide != null && Settings.Global.getInt(getContentResolver(), "enable_freeform_support", 0) == 1;
    }

    /** YouTube does by default; any app can be switched from its long-press menu. */
    private boolean onCard(String pkg) {
        return canWindow() && prefs.getBoolean("card:" + pkg, pkg.equals("com.google.android.youtube"));
    }

    private Bundle cardWindow() {
        View card = music.root;
        if (card.getWidth() == 0) return null;
        int[] at = new int[2];
        card.getLocationOnScreen(at);
        Bundle b = android.app.ActivityOptions.makeBasic()
                .setLaunchBounds(new android.graphics.Rect(at[0], at[1], at[0] + card.getWidth(), at[1] + card.getHeight()))
                .toBundle();
        b.putInt("android.activity.windowingMode", 5); // WINDOWING_MODE_FREEFORM; no public setter in API 28
        return b;
    }

    private void appMenu(final Apps.App a) {
        final boolean pinned = apps.isPinned(a);
        final String pkg = a.cn.getPackageName();
        final boolean can = canWindow(), on = onCard(pkg);
        String pin = pinned ? "Remove from home" : "Add to home";
        String[] items = can
                ? new String[]{pin, "App info", "Uninstall", on ? "Open full screen" : "Open on music card", "Cancel"}
                : new String[]{pin, "App info", "Uninstall", "Cancel"};
        dialog = BigMenu.show(this, a.label, null, items, idx -> {
            if (idx == 0) {
                if (!apps.togglePin(a)) Toast.makeText(this, "Home dock is full (6)", Toast.LENGTH_SHORT).show();
                buildDock();
            } else if (idx == 1) {
                appInfo(this, pkg);
            } else if (idx == 2) {
                uninstall(this, pkg);
            } else if (can && idx == 3) {
                prefs.edit().putBoolean("card:" + pkg, !on).apply(); // remembered for next time too
                launch(a);
            }
        });
    }

    private void toolsMenu() {
        dialog = BigMenu.show(this, "Tools", null, new String[]{"Change background", "Remove background",
                "Check for updates", "Activity", "Firewall",
                "Debloat", PcLink.running() ? "PC link (on)" : "PC link", "Night screen", "VLC ready", "Setup", "Distance",
                "Clock position", "Half-black photo", "Cancel"}, idx -> {
            if (idx == 0) pickBackground();
            else if (idx == 1) removeBackground();
            else if (idx == 2) checkUpdates();
            else if (idx == 3) startActivity(new Intent(this, Monitor.class));
            else if (idx == 4) startActivity(new Intent(this, Network.class));
            else if (idx == 5) startActivity(new Intent(this, Debloat.class));
            else if (idx == 6) {
                if (!PcLink.running()) PcLink.start(this);
                handler.postDelayed(this::pcLinkDialog, 400);
            }
            else if (idx == 7) startActivity(new Intent(this, NightSettings.class));
            else if (idx == 8) spotifyMenu();
            else if (idx == 9) startActivity(new Intent(this, Setup.class));
            else if (idx == 10) distanceMenu();
            else if (idx == 11) clockMenu();
            else if (idx == 12) pickImage(REQ_PICK_HALF);
        });
    }

    private void spotifyMenu() {
        final boolean on = SpotifyKeeper.enabled(this);
        String msg = "Keeps VLC loaded in the background so it starts playing instantly and isn't closed when "
                + "memory runs low. If it gets closed anyway, Android restarts it. No extra CPU use; VLC keeps "
                + "its usual memory all the time."
                + (SpotifyKeeper.mediaService(this) == null ? "\n\nVLC isn't installed (or is disabled)."
                        : on ? "\n\nNow: " + SpotifyKeeper.state() : "");
        dialog = BigMenu.show(this, "Keep VLC ready", msg,
                new String[]{on ? "Turn off" : "Turn on", "Close"}, idx -> {
                    if (idx != 0) return;
                    SpotifyKeeper.setEnabled(this, !on);
                    Toast.makeText(this, on ? "VLC is no longer kept ready" : "Keeping VLC ready", Toast.LENGTH_SHORT).show();
                });
    }

    /** Manual check: asks GitHub right away, then offers Update now / automatic checks. */
    private void checkUpdates() {
        dialog = BigMenu.show(this, "Checking for updates…", "Asking GitHub for the latest release.",
                new String[]{"Close"}, null);
        Updater.checkNow(this, (ver, err) -> {
            if (dialog != null) dialog.dismiss();
            if (isFinishing() || !resumed) return;
            String version;
            try { version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
            catch (PackageManager.NameNotFoundException e) { version = "?"; }
            final boolean auto = Updater.autoEnabled(this);
            String autoLabel = auto ? "Daily checks: On" : "Daily checks: Off";
            String msg = (err != null ? "Couldn't check: " + err + "."
                    : ver != null ? "Version " + ver + " is available. You have " + version + "."
                    : "You have the latest version (" + version + ").")
                    + "\n\nUpdates come from this app's GitHub releases. The check sends no data about you or this unit.";
            String[] items = ver != null ? new String[]{"Update now", autoLabel, "Later"}
                    : new String[]{"Close", autoLabel};
            dialog = BigMenu.show(this, ver != null ? "Update available" : "Updates", msg, items, idx -> {
                String pick = items[idx];
                if (pick.equals("Update now")) {
                    Toast.makeText(this, "Downloading " + ver + "…", Toast.LENGTH_SHORT).show();
                    Updater.install(getApplicationContext());
                } else if (pick.equals(autoLabel)) {
                    Updater.setAuto(this, !auto);
                    Toast.makeText(this, auto ? "Daily update checks off" : "Will check once a day", Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private void pcLinkDialog() {
        if (!PcLink.running()) {
            Toast.makeText(this, "PC link could not start", Toast.LENGTH_LONG).show();
            return;
        }
        boolean touch = RemoteControl.ready();
        String msg = "Address  http://" + PcLink.address() + "\nPIN  " + PcLink.pin()
                + "\n\nOpen the address in a browser on your PC (same Wi-Fi) to see and control this screen."
                + (touch ? "" : "\n\nFor touch control, turn on \"HU Launcher remote & helper\" in Accessibility (one-time).");
        String[] items = touch ? new String[]{"Close", "Stop PC link"}
                : new String[]{"Turn on touch control", "Close", "Stop PC link"};
        dialog = BigMenu.show(this, "PC link is on", msg, items, idx -> {
            String pick = items[idx];
            if (pick.equals("Stop PC link")) PcLink.stop(this);
            else if (pick.equals("Turn on touch control")) {
                try { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
                catch (RuntimeException e) { Toast.makeText(this, "Accessibility settings are hidden on this unit", Toast.LENGTH_LONG).show(); }
            }
        });
    }

    static void appInfo(Context c, String pkg) {
        try {
            c.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            Toast.makeText(c, "App info is blocked on this unit", Toast.LENGTH_LONG).show();
        }
    }

    static void uninstall(Context c, String pkg) {
        try {
            c.startActivity(new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkg))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            appInfo(c, pkg);
        }
    }

    static boolean isDefaultHome(Context c) {
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ResolveInfo r = c.getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
        return r != null && r.activityInfo != null && c.getPackageName().equals(r.activityInfo.packageName);
    }

    /** First runs: the permissions screen once, then become the home app, then offer the bloat scan once. */
    private void onboard() {
        if (onboardShown || isFinishing() || (dialog != null && dialog.isShowing())) return;
        if (!hasWindowFocus()) return; // something is on top (e.g. Setup); try again on next resume
        if (Setup.needed(this)) { // onboardShown stays false: the next steps run when you come back
            prefs.edit().putBoolean(Setup.DONE, true).apply();
            startActivity(new Intent(this, Setup.class));
            return;
        }
        onboardShown = true;
        if (!isDefaultHome(this)) {
            int asked = prefs.getInt("homeAsked", 0);
            if (asked >= 3) return;
            prefs.edit().putInt("homeAsked", asked + 1).apply();
            dialog = BigMenu.show(this, "Make this your home screen?",
                    "Pick \"HU Launcher\" and choose \"Always\" so the Home button comes here.",
                    new String[]{"Choose home app", "Not now"}, idx -> { if (idx == 0) chooseHome(); });
        } else if (!prefs.getBoolean("debloatOffered", false)) {
            prefs.edit().putBoolean("debloatOffered", true).apply();
            dialog = BigMenu.show(this, "Scan for bloat?",
                    "Checks every installed app and walks you through disabling the junk, one by one. "
                            + "You can also let your PC decide. It's always under All apps → Debloat.",
                    new String[]{"Scan now", "Later"}, idx -> {
                        if (idx == 0) startActivity(new Intent(this, Debloat.class));
                    });
        }
    }

    private void chooseHome() { chooseHome(this); }

    static void chooseHome(Context c) {
        try {
            c.startActivity(new Intent(Settings.ACTION_HOME_SETTINGS));
            return;
        } catch (RuntimeException ignored) { }
        // Fallback: the system "Complete action using" picker (has an "Always" button).
        try {
            c.startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            Toast.makeText(c, "Open Settings → Apps → Default apps → Home", Toast.LENGTH_LONG).show();
        }
    }
}
