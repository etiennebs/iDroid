// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

/**
 * Who the screen's edges belong to (#87): iOS, or Android.
 *
 * <p>Immersive mode alone does not keep iOS's swipes. A swipe down from the top or up from the
 * bottom first brings Android's bars in for a moment, and a second one while they show opens
 * the notification shade or goes to Android's Home. No setting an ordinary app may change stops
 * that on Android 11 and later (policy_control is gone; StatusBarManager.disable needs
 * STATUS_BAR, which no app outside the system image is granted). What Android does give any app
 * is screen pinning (Activity.startLockTask): with the user's yes in the system's own dialog,
 * the task is pinned, the shade cannot be pulled down, heads-up notifications are held back and
 * the Home and Overview gestures stay in the task (LockTaskController's STATUS_BAR_MASK_PINNED,
 * and the launcher's own pinned-screen handling). Swipes from the edges are then iOS's. Back
 * keeps working, and the system's own way out of pinning (swipe up and hold, or Back and
 * Overview held together) stays, so nobody is locked in by a crash.
 *
 * <p>With Shizuku (ShizukuLink) running and iDroid allowed, there is a better way, and no
 * pinning: SystemBars has Android's Home, Recents, notification shade and heads-up alerts
 * turned off as the shell user would (the status bar's disable flags, as Android's own setup
 * wizard and kiosk mode use them), while iOS is in front and its controls are on. Swipes from
 * the bottom then reach iOS alone; Back is still Android's gesture, which MainActivity hands
 * to iOS (its back swipe from the left edge, Home from the right). The flags are taken off as
 * soon as the window goes behind or loses focus, on the switch to Android's controls, and by
 * the system itself if iDroid's process dies (SystemBarsHelper). Where Shizuku goes away or
 * the flags fail, pinning is asked for again.
 *
 * <p>The other mode is Android's controls: the bars shown, no edge kept back from Android's
 * Back, nothing pinned, Back leaving the app. Holding both volume buttons for {@link #HOLD_MS}
 * switches between the two (MainActivity.volumeKey).
 *
 * <p>Pinning is asked for once per lock: when iOS first shows after the app starts, and again
 * when the user switches back to iOS's controls. A "No thanks" in the system's dialog is not
 * reported to the app; it is not asked again until the next lock, so it never nags. A launch of
 * another task while pinned would be refused by the system ("App is pinned"), so pinning is
 * ended first (beforeLaunch) and asked for again on return.
 *
 * <p>The state is the process's: a recreated activity (restart of iOS, a language change) keeps
 * it, a new process starts with iOS's controls again.
 */
final class GestureLock {
    private static final String TAG = "iDroidGestures";
    /** Panel prefs: whether iOS's controls also pin the task (on unless turned off). */
    static final String PIN = "gesture-pin";
    /** How long both volume buttons are held to switch modes. */
    static final long HOLD_MS = 3000;
    /** Wait after iOS appears before the pinning dialog, so it does not cover the splash's fade. */
    private static final long ASK_DELAY_MS = 1200;

    private static boolean androidControls;   // main thread: Android's bars and gestures are on
    private static boolean pinWanted = true;  // main thread: pinning is to be asked for when possible
    private static boolean relockAfterLaunch; // main thread: pinning was ended for a launch
    private static boolean barsToldOnce;      // main thread: the switch's toast was shown for the flags

    interface Host {
        /** iOS is on the panel, the window is in front, focused and the whole screen's. */
        boolean canPin();
        /** Apply the current mode to the window's bars, edges and panel. */
        void applyMode();
    }

    private final Activity activity;
    private final Host host;
    private final boolean pinnable;  // iPhone and iPad: their swipes come in from the glass's edges
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean asking;  // main thread: ask is posted
    private boolean barsOff; // main thread: this window has SystemBars on (Android's controls off)
    private boolean usedBars; // main thread: SystemBars was usable at the last look
    private final Runnable ask = () -> {
        asking = false;
        askNow();
    };
    private final Runnable shizukuChanged = this::shizukuChanged;

    GestureLock(Activity activity, Host host, boolean pinnable) {
        this.activity = activity;
        this.host = host;
        this.pinnable = pinnable;
        usedBars = SystemBars.usable();
        ShizukuLink.addListener(shizukuChanged);
    }

    /** The activity is destroyed: Android's controls back, no more listening. */
    void destroy() {
        cancel();
        ShizukuLink.removeListener(shizukuChanged);
    }

    static boolean androidControls() {
        return androidControls;
    }

    static boolean pinEnabled(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(PIN, true);
    }

    /** Both volume buttons held for HOLD_MS: the other mode, said in a toast. */
    void toggle() {
        androidControls = !androidControls;
        cancel();
        if (androidControls) {
            pinWanted = false;
            relockAfterLaunch = false;
            unpin();
        } else {
            pinWanted = true;
        }
        Log.i(TAG, androidControls ? "Android's controls" : "iOS's controls");
        host.applyMode();
        if (!androidControls && useBars()) barsToldOnce = true;  // this toast says it
        Toast.makeText(activity, androidControls ? R.string.gestures_android : R.string.gestures_ios,
                Toast.LENGTH_LONG).show();
        maybeAsk();
    }

    /**
     * Something that may let pinning be asked for happened (iOS appeared, the window came to
     * the front or got focus). Asks after a short wait, if still possible then; a wait under way
     * is not started over.
     */
    void maybeAsk() {
        if (useBars()) {
            holdBars();
            return;
        }
        if (asking || !wantsPin()) return;
        asking = true;
        handler.postDelayed(ask, ASK_DELAY_MS);
    }

    /**
     * The window goes behind or loses focus: no dialog for a window that is not there, and
     * Android's controls back (SystemBars) while iOS is not the one being used.
     */
    void cancel() {
        handler.removeCallbacks(ask);
        asking = false;
        releaseBars();
    }

    /** SystemBars instead of pinning: wherever pinning would be wanted, and Shizuku lets it. */
    private boolean useBars() {
        return pinnable && !androidControls && pinEnabled(activity) && SystemBars.usable();
    }

    /** Android's controls off, if this window is where iOS is shown and used now. */
    private void holdBars() {
        if (barsOff || activity.isFinishing() || activity.isDestroyed() || !host.canPin()) return;
        if (lockState() == ActivityManager.LOCK_TASK_MODE_PINNED) unpin();  // pinned before Shizuku came
        pinWanted = relockAfterLaunch = false;
        barsOff = true;
        SystemBars.set(activity, true);
        Log.i(TAG, "Android's controls off (Shizuku)");
        if (!barsToldOnce) {  // no dialog says it, as pinning's does: once, how to get them back
            barsToldOnce = true;
            Toast.makeText(activity, R.string.gestures_ios_shizuku, Toast.LENGTH_LONG).show();
        }
    }

    private void releaseBars() {
        if (!barsOff) return;
        barsOff = false;
        SystemBars.set(activity, false);
    }

    /** Shizuku came, went, was allowed or failed: the flags or pinning, whichever now applies. */
    private void shizukuChanged() {
        boolean usable = SystemBars.usable();
        if (usable == usedBars) return;
        usedBars = usable;
        if (!usable) {
            releaseBars();
            pinWanted = true;  // pinning instead, asked for once
        }
        if (!activity.isFinishing() && !activity.isDestroyed()) maybeAsk();
    }

    private boolean wantsPin() {
        return pinnable && !androidControls && (pinWanted || relockAfterLaunch) && pinEnabled(activity)
                && !SystemBars.usable();
    }

    private void askNow() {
        if (!wantsPin() || activity.isFinishing() || activity.isDestroyed() || !host.canPin()) return;
        pinWanted = relockAfterLaunch = false;  // asked: once, whatever the answer
        if (lockState() != ActivityManager.LOCK_TASK_MODE_NONE) return;  // already pinned (or kiosk)
        try {
            activity.startLockTask();  // the system's dialog: "Pin iDroid?"
        } catch (RuntimeException e) {  // not the front task after all, or the system said no
            Log.w(TAG, "Cannot pin", e);
        }
    }

    /**
     * About to start an activity: in a pinned task, any other task is refused (Settings has its
     * own; a browser, a share target, a file picker's result are another app's). Pinning ends
     * first and is asked for again when iDroid is back in front.
     */
    void beforeLaunch() {
        if (lockState() != ActivityManager.LOCK_TASK_MODE_PINNED) return;
        if (unpin()) relockAfterLaunch = !androidControls;
    }

    private boolean unpin() {
        if (lockState() != ActivityManager.LOCK_TASK_MODE_PINNED) return false;
        try {
            activity.stopLockTask();
            return true;
        } catch (RuntimeException e) {  // pinned by someone else (the system's Recents menu, another uid)
            Log.w(TAG, "Cannot unpin", e);
            return false;
        }
    }

    private int lockState() {
        ActivityManager am = activity.getSystemService(ActivityManager.class);
        return am == null ? ActivityManager.LOCK_TASK_MODE_NONE : am.getLockTaskModeState();
    }
}
