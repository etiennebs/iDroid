// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Locale;

/**
 * How iOS's controls and Android's share the phone, in the user's words: screen pinning (and
 * where a Galaxy hides it), Shizuku mode, the volume-button chord that gives Android its controls
 * back, the screenshot, Back, and what the Wi-Fi list in iOS needs. The first-run guide shows it
 * as a step before the firmware (SetupActivity); Settings opens it as a page of its own
 * ({@link #show}). The facts are GestureLock's and MainActivity.volumeKey's; keep them in step.
 */
final class ControlsGuide {
    private static final String SHIZUKU = "moe.shizuku.privileged.api";
    private static final String SHIZUKU_RELEASES = "https://github.com/RikkaApps/Shizuku/releases";
    private static final int LOCATION_REQUEST = 7301;

    private ControlsGuide() { }

    /** Whether the guide applies to the device the app is now: the iPhone's and iPad's controls. */
    static boolean applies(Context c) {
        return Device.current(c).ios();
    }

    /** Opens the guide as a page over {@code a}, with a Done button; Back closes it too. */
    static void show(Activity a) {
        if (a.isFinishing() || a.isDestroyed()) return;
        Ui ui = new Ui(a);
        Dialog d = new Dialog(a, R.style.Theme_Idroid);
        LinearLayout root = new LinearLayout(a);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ui.bg);
        int pad = ui.dp(24);
        root.setPadding(pad, ui.dp(32), pad, ui.dp(16));
        TextView title = ui.text(root, a.getText(R.string.controls_title), 28, ui.textPrimary, 0);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(0, ui.dp(4), 0, ui.dp(8));
        ScrollView scroll = new ScrollView(a);
        LinearLayout body = new LinearLayout(a);
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body);
        ui.column(body);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        fill(ui, body);
        LinearLayout bar = new LinearLayout(a);
        bar.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        bar.setPadding(0, ui.dp(12), 0, 0);
        Button done = new Button(a);
        done.setText(R.string.controls_done);
        ui.primary(done);
        done.setOnClickListener(v -> d.dismiss());
        bar.addView(done);
        root.addView(bar, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        d.setContentView(root);
        if (d.getWindow() != null)
            d.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        d.show();
    }

    /** Adds the guide's sections to {@code body} (the setup step's page, or show's). */
    static void fill(Ui ui, LinearLayout body) {
        Activity a = ui.a;
        text(ui, body, a.getText(R.string.controls_intro), 16, ui.textPrimary);

        // Screen pinning: where it is on this phone first, the other kind's path under it.
        boolean samsung = Build.MANUFACTURER.toLowerCase(Locale.ROOT).contains("samsung");
        heading(ui, body, R.string.controls_pin_heading);
        text(ui, body, a.getText(samsung ? R.string.controls_pin_samsung : R.string.controls_pin_generic), 15, ui.textPrimary);
        text(ui, body, a.getText(samsung ? R.string.controls_pin_other_generic : R.string.controls_pin_other_samsung),
                13, ui.textSecondary);
        text(ui, body, a.getText(R.string.controls_pin_accept), 15, ui.textPrimary);
        body.addView(new State(ui, false), ui.wrap(0));
        ui.button(body, a.getString(R.string.controls_pin_open), v -> open(a, Settings.ACTION_SECURITY_SETTINGS));

        heading(ui, body, R.string.controls_shizuku_heading);
        text(ui, body, a.getText(R.string.controls_shizuku_body), 15, ui.textPrimary);
        text(ui, body, a.getText(R.string.controls_shizuku_note), 13, ui.textSecondary);
        ui.button(body, a.getString(R.string.controls_shizuku_get), v -> {
            if (!view(a, "market://details?id=" + SHIZUKU))
                view(a, "https://play.google.com/store/apps/details?id=" + SHIZUKU);
        });
        ui.button(body, a.getString(R.string.controls_shizuku_github), v -> view(a, SHIZUKU_RELEASES));
        ui.button(body, a.getString(R.string.controls_open_developer), v -> {
            // Not there until Build number has been tapped: About phone is where that is done.
            if (!start(a, new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)))
                open(a, Settings.ACTION_DEVICE_INFO_SETTINGS);
        });

        heading(ui, body, R.string.controls_leave_heading);
        text(ui, body, a.getText(R.string.controls_leave_body), 15, ui.textPrimary);
        text(ui, body, a.getText(R.string.controls_leave_escape), 13, ui.textSecondary);

        heading(ui, body, R.string.controls_buttons_heading);
        text(ui, body, a.getText(R.string.controls_buttons_body), 15, ui.textPrimary);

        heading(ui, body, R.string.controls_wifi_heading);
        text(ui, body, a.getText(R.string.controls_wifi_body), 15, ui.textPrimary);
        body.addView(new State(ui, true), ui.wrap(0));
    }

    /**
     * The lines that say how things stand (pinning, location), with what changes them. Said
     * again each time the window comes back into focus: from Android's settings or its
     * permission dialog.
     */
    private static final class State extends LinearLayout {
        private final Ui ui;
        private final boolean location;

        State(Ui ui, boolean location) {
            super(ui.a);
            this.ui = ui;
            this.location = location;
            setOrientation(VERTICAL);
            refresh();
        }

        @Override
        public void onWindowFocusChanged(boolean focused) {
            super.onWindowFocusChanged(focused);
            if (focused) refresh();
        }

        private void refresh() {
            removeAllViews();
            Activity a = ui.a;
            if (!location) {
                Boolean pinning = pinningOn(a);
                if (pinning != null)  // where Android will not say, the steps above are the word
                    ui.check(this, a.getText(R.string.controls_pin_state),
                            a.getString(pinning ? R.string.controls_pin_on : R.string.controls_pin_off),
                            pinning ? ui.ok : ui.warn);
                return;
            }
            boolean fine = a.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
            boolean coarse = a.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
            ui.check(this, a.getText(R.string.controls_location_state),
                    a.getString(fine ? R.string.controls_location_granted
                            : coarse ? R.string.controls_location_approximate : R.string.controls_location_denied),
                    fine ? ui.ok : ui.warn);
            if (!fine) {
                ui.button(this, a.getString(R.string.controls_location_allow), v -> a.requestPermissions(new String[] {
                        Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION},
                        LOCATION_REQUEST));
                // Android stops asking after two refusals: the app's own page is where it is given then.
                ui.button(this, a.getString(R.string.controls_app_settings), v -> start(a,
                        new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + a.getPackageName()))));
            }
            boolean on = locationOn(a);
            ui.check(this, a.getText(R.string.controls_location_on_state),
                    a.getString(on ? R.string.controls_location_on : R.string.controls_location_off), on ? ui.ok : ui.warn);
            if (!on) ui.button(this, a.getString(R.string.controls_location_open),
                    v -> open(a, Settings.ACTION_LOCATION_SOURCE_SETTINGS));
        }
    }

    // ---- how things stand ----

    /**
     * Whether screen pinning is allowed in Android's settings, or null where the system does not
     * tell an app (the setting is not a public one; read where the system lets it be read).
     */
    static Boolean pinningOn(Context c) {
        android.content.ContentResolver cr = c.getContentResolver();
        try {
            String v = Settings.System.getString(cr, "lock_to_app_enabled");
            if (v != null) return !"0".equals(v.trim());
        } catch (RuntimeException ignored) {
            // Not readable by apps on this version.
        }
        try {
            String v = Settings.Secure.getString(cr, "lock_to_app_enabled");
            if (v != null) return !"0".equals(v.trim());
        } catch (RuntimeException ignored) {
            // Not readable by apps on this version.
        }
        return null;
    }

    @SuppressWarnings("deprecation")
    static boolean locationOn(Context c) {
        if (Build.VERSION.SDK_INT >= 28) {
            LocationManager lm = c.getSystemService(LocationManager.class);
            return lm != null && lm.isLocationEnabled();
        }
        return Settings.Secure.getInt(c.getContentResolver(), Settings.Secure.LOCATION_MODE,
                Settings.Secure.LOCATION_MODE_OFF) != Settings.Secure.LOCATION_MODE_OFF;
    }

    // ---- views and ways out ----

    private static void heading(Ui ui, LinearLayout body, int text) {
        TextView t = ui.text(body, ui.a.getText(text), 18, ui.textPrimary, ui.dp(28));
        t.setTypeface(Typeface.DEFAULT_BOLD);
    }

    private static TextView text(Ui ui, LinearLayout body, CharSequence s, float sp, int color) {
        return ui.text(body, s, sp, color, ui.dp(12));
    }

    private static void open(Activity a, String action) {
        if (!start(a, new Intent(action))) start(a, new Intent(Settings.ACTION_SETTINGS));
    }

    private static boolean view(Activity a, String uri) {
        return start(a, new Intent(Intent.ACTION_VIEW, Uri.parse(uri)));
    }

    private static boolean start(Activity a, Intent i) {
        try {
            a.startActivity(i);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }
}
