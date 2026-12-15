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
 * `cmd statusbar` holds the flags with a token of its own, so nothing clears them when a
 * client dies. Two layers put Android's behaviour back:
 * - the app clears them whenever the panel stops being the top resumed activity (pause, another
 *   window taking the top in multi-window, picture in picture, destroy, an uncaught exception);
 * - a watchdog, one per phone, started through Shizuku before any flag is set and outliving
 *   both iDroid and Shizuku (its own session), checks every two seconds whether iDroid has a
 *   resumed activity and clears the flags when it has had none for two checks in a row, then
 *   exits. So a killed app, a stopped Shizuku or a cached process cannot leave them set. A
 *   reboot also clears them (SystemUI keeps them in memory only).
 * The guard is used only on iOS devices (the watch's volume keys are its crown, which would lose
 * the emergency exit). Holding both volume keys for three seconds suspends the guard and leaves
 * for Android's Home; the watchdog then clears the flags even if Shizuku has gone.
 */
final class GestureGuard {
    static final String PREFS = "gestures";
    static final String ENABLED = "guard";         // off by default: needs Shizuku and consent
    static final String SHADE = "block_shade";     // the top edge: shade and Quick Settings
    static final String NAVIGATION = "block_nav";  // the bottom edge: Home and Recents
    private static final String TAG = "iDroid";
    private static final String UNKNOWN = "?";    // what SystemUI holds is not known yet
    // The watchdog's pid file; /data/local/tmp is the shell user's (Shizuku runs as shell).
    private static final String PID_FILE = "/data/local/tmp/.idroid-gesture-guard.pid";

    private static final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "gesture guard");
        t.setDaemon(true);
        return t;
    });
    private static boolean wanted;      // the panel is the top resumed activity and the guard is on
    private static boolean suspended;   // the emergency exit, until the panel is next resumed
    // The flags SystemUI holds from us: "" none, UNKNOWN at start (a previous process may
    // have left some), so the first clear is always sent.
    private static volatile String applied = UNKNOWN;
    private static boolean initialized;

    private GestureGuard() { }

    static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean enabled(Context c) {
        return Device.current(c).ios() && prefs(c).getBoolean(ENABLED, false);
    }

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

    /**
     * The panel became the top resumed activity. Only a real resume ({@code resumed}) ends an
     * emergency suspension; regaining the top in multi-window does not.
     */
    static void foreground(Context c, boolean resumed) {
        if (resumed) suspended = false;
        wanted = enabled(c);
        if (wanted && !suspended) apply(c); else background();
    }

    /** The panel is no longer the top resumed activity, or the guard was switched off. */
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
            if (!wanted || suspended) return;  // left the front while this waited
            // No flag without a running watchdog: it is what restores Android if all else fails.
            if (!joined.isEmpty() && !watchdog(packageName)) {
                Log.w(TAG, "Gesture guard: no watchdog, leaving Android's gestures on");
                return;
            }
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
        int status = ShizukuLink.run(5, command.toArray(new String[0]));
        if (status == 0) applied = flags;
        else {
            applied = UNKNOWN;  // send the next change whatever it is
            Log.w(TAG, "Gesture guard: send-disable-flag " + flags + " exited " + status);
        }
    }

    // From the crash handler: wait, briefly, for the flags to be cleared before the process ends.
    private static void clearNow() {
        try {
            Future<?> done = worker.submit(() -> set(""));
            done.get(1500, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
            // The watchdog clears them once iDroid has no resumed activity.
        }
    }

    /**
     * Makes sure the watchdog runs: starts it if its pid file names no live process, and waits
     * for it to write its pid (the handshake) before saying yes. One watchdog serves every
     * iDroid process; it exits once it has cleared the flags, and the next apply starts another.
     * Its only input is the package name, checked to be a plain Java package name.
     */
    private static boolean watchdog(String packageName) {
        if (!packageName.matches("[A-Za-z0-9_.]+")) return false;
        String loop = "echo $$ > " + PID_FILE + "; m=0; "
                + "while sleep 2; do "
                + "if dumpsys activity activities 2>/dev/null | grep ResumedActivity | grep -q \" $1/\"; "
                + "then m=0; else m=$((m+1)); fi; "
                + "[ $m -ge 2 ] && break; done; "
                + "cmd statusbar send-disable-flag; rm -f " + PID_FILE;
        String script = "f=" + PID_FILE + "; p=$(cat $f 2>/dev/null); "
                + "[ -n \"$p\" ] && kill -0 \"$p\" 2>/dev/null && exit 0; "
                + "rm -f $f; "
                + "setsid sh -c '" + loop + "' sh \"$1\" </dev/null >/dev/null 2>&1 & "
                + "i=0; while [ $i -lt 30 ]; do [ -s $f ] && exit 0; sleep 0.1; i=$((i+1)); done; exit 1";
        return ShizukuLink.run(6, "sh", "-c", script, "sh", packageName) == 0;
    }
}
