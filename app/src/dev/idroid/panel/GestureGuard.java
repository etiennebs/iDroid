// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * While iOS is in front, asks SystemUI (through Shizuku, as the shell user) not to take the
 * swipes iOS needs: the notification shade and Quick Settings from the top edge, and the Home
 * and Recents gestures from the bottom edge. Android's own way of turning these off
 * (StatusBarManager's disable flags, `cmd statusbar send-disable-flag`), the one a setup
 * wizard or lock-task mode uses, so nothing in Android is modified and the touches, no longer
 * taken by SystemUI or the launcher, reach the app (and so iOS) as any other touch does.
 *
 * Android's flags are put back whenever iDroid leaves the front: on pause, on an uncaught
 * exception (before the process dies), and, if the process is killed outright, by a small
 * watchdog started through Shizuku that clears them once iDroid's process is gone. They are
 * also cleared when the app starts, in case all of that was missed (Shizuku stopped first).
 * Holding both volume keys for three seconds suspends the guard and leaves for Android's Home.
 */
final class GestureGuard {
    static final String PREFS = "gestures";
    static final String ENABLED = "guard";         // off by default: needs Shizuku and consent
    static final String SHADE = "block_shade";     // the top edge: shade and Quick Settings
    static final String NAVIGATION = "block_nav";  // the bottom edge: Home and Recents
    private static final String TAG = "iDroid";

    private static final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "gesture guard");
        t.setDaemon(true);
        return t;
    });
    private static boolean wanted;      // the panel is in front and the guard is on (main thread)
    private static boolean suspended;   // the emergency exit, until the panel is next resumed
    private static volatile String applied = "";  // the flags SystemUI has from us ("" for none)
    private static boolean watchdog;    // (worker thread)
    private static boolean initialized;

    private GestureGuard() { }

    static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean enabled(Context c) { return prefs(c).getBoolean(ENABLED, false); }

    /** Once per process, from MainActivity.onCreate. */
    static void init(Context context) {
        if (initialized) return;
        initialized = true;
        Context app = context.getApplicationContext();
        ShizukuLink.addListener(() -> {
            if (wanted && !suspended) apply(app);
            else if (ShizukuLink.ready()) worker.execute(() -> set(""));  // left over from a killed process
        });
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            if (!applied.isEmpty()) clearNow();
            if (previous != null) previous.uncaughtException(thread, error);
        });
    }

    /** The panel is in front (onResume, and focus regained). */
    static void foreground(Context c) {
        suspended = false;
        wanted = enabled(c);
        if (wanted) apply(c); else background();
    }

    /** The panel is leaving the front, or the guard was switched off. */
    static void background() {
        wanted = false;
        worker.execute(() -> set(""));
    }

    /** The emergency exit: Android's gestures back until the panel is resumed again. */
    static void suspend() {
        suspended = true;
        background();
    }

    private static void apply(Context c) {
        SharedPreferences p = prefs(c);
        ArrayList<String> flags = new ArrayList<>();
        if (p.getBoolean(SHADE, true)) {
            flags.add("statusbar-expansion");
            flags.add("quick-settings");
        }
        if (p.getBoolean(NAVIGATION, true)) {
            flags.add("home");
            flags.add("recents");
        }
        String joined = android.text.TextUtils.join(" ", flags);
        String packageName = c.getPackageName();
        worker.execute(() -> {
            if (!joined.isEmpty()) startWatchdog(packageName);
            set(joined);
        });
    }

    // On the worker. A command per change; the last one SystemUI took is remembered.
    private static void set(String flags) {
        if (flags.equals(applied) || !ShizukuLink.ready()) return;
        ArrayList<String> command = new ArrayList<>();
        command.add("cmd");
        command.add("statusbar");
        command.add("send-disable-flag");
        if (!flags.isEmpty()) for (String f : flags.split(" ")) command.add(f);
        int status = ShizukuLink.run(command.toArray(new String[0]));
        if (status == 0) applied = flags;
        else Log.w(TAG, "Gesture guard: send-disable-flag " + flags + " exited " + status);
    }

    // From the crash handler: wait, briefly, for the flags to be cleared before the process ends.
    private static void clearNow() {
        try {
            Future<?> done = worker.submit(() -> set(""));
            done.get(1500, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
            // The watchdog clears them once the process is gone.
        }
    }

    // A shell process, outside Shizuku's hold on its children (it is put in its own session),
    // that clears the flags once this process is gone, however it went (killed for memory,
    // force-stopped). It checks the process is still iDroid's, not a reused pid.
    private static void startWatchdog(String packageName) {
        if (watchdog || !packageName.matches("[A-Za-z0-9_.]+")) return;
        int pid = android.os.Process.myPid();
        String script = "p=" + pid + "; n=" + packageName + "; "
                + "while case \"$(cat /proc/$p/cmdline 2>/dev/null)\" in \"$n\"*) true;; *) false;; esac; "
                + "do sleep 2; done; cmd statusbar send-disable-flag";
        int status = ShizukuLink.run("sh", "-c",
                "setsid sh -c '" + script + "' </dev/null >/dev/null 2>&1 &");
        watchdog = status == 0;
    }
}
