// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.File;

/**
 * iOS sleeps while nobody looks at it. An iPhone whose screen is off has its processor asleep;
 * iOS here kept running at full speed whenever iDroid was behind another app or the phone's
 * screen was off: its daemons, widgets and timers, for nobody, on the phone's battery. After
 * {@link #delayMs} out of sight, every guest process (ikernel's, as killAll finds them) is
 * stopped (SIGSTOP), and continued (SIGCONT) the moment the iOS screen is back.
 *
 * <p>Not while iOS plays sound (music or a podcast in the background, AudioLink): that is
 * looked at again a minute later. iOS's clocks read the hardware counter, which runs on through
 * this as it runs through Android's own deep sleep, so to iOS a stop is no different from the
 * phone's processor sleeping, which it already lives with whenever the phone sleeps with
 * iDroid open. The GPU's host is not stopped: without clients it has nothing to do. A
 * shutdown or restart kills stopped processes as any other (SIGKILL).
 */
final class IosSleep {
    private static final String TAG = "iDroid";
    /** Panel prefs: seconds out of sight before iOS sleeps; 0 never. */
    static final String PREF = "ios-sleep-seconds";
    static final int DEFAULT_SECONDS = 120;
    private static final long AUDIO_RECHECK_MS = 60_000;

    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static Context app;
    private static boolean asleep;       // main thread
    private static long asleepSince;     // main thread
    private static final Runnable sleep = IosSleep::sleepNow;

    private IosSleep() {}

    static int delaySeconds(Context c) {
        SharedPreferences p = c.getSharedPreferences("panel", Context.MODE_PRIVATE);
        return Math.max(0, p.getInt(PREF, DEFAULT_SECONDS));
    }

    /** The iOS screen went out of sight (MainActivity.onStop). Main thread. */
    static void away(Context c) {
        app = c.getApplicationContext();
        handler.removeCallbacks(sleep);
        int s = delaySeconds(app);
        if (s > 0) handler.postDelayed(sleep, s * 1000L);
    }

    /** The iOS screen is back (MainActivity.onStart), or something needs iOS awake now. */
    static void wake() {
        handler.removeCallbacks(sleep);
        if (!asleep) return;
        asleep = false;
        long slept = SystemClock.elapsedRealtime() - asleepSince;
        int n = signalAll(OsConstants.SIGCONT);
        Log.i(TAG, "iOS sleep: woke " + n + " processes after " + slept / 1000 + " s");
    }

    /** wake(), from any thread (an IPA to install arrives while iOS sleeps). */
    static void wakeSoon() {
        handler.post(IosSleep::wake);
    }

    private static void sleepNow() {
        if (asleep || app == null || !Kernel.started()) return;
        // iOS plays in the background, or an IPA is being installed into it: let it.
        if (AudioLink.playedWithin(15_000) || Installer.busy()) {
            handler.postDelayed(sleep, AUDIO_RECHECK_MS);
            return;
        }
        int n = signalAll(OsConstants.SIGSTOP);
        if (n == 0) return;
        signalAll(OsConstants.SIGSTOP);  // a child forked while the first pass ran
        asleep = true;
        asleepSince = SystemClock.elapsedRealtime();
        Log.i(TAG, "iOS sleep: stopped " + n + " processes");
    }

    /** Sends sig to every process of this app's uid running ikernel; returns how many. */
    private static int signalAll(int sig) {
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return 0;
        int self = android.os.Process.myPid();
        int uid = android.os.Process.myUid();
        int n = 0;
        for (File e : entries) {
            int pid;
            try {
                pid = Integer.parseInt(e.getName());
            } catch (NumberFormatException x) {
                continue;
            }
            if (pid == self) continue;
            try {
                if (Os.stat(e.getPath()).st_uid != uid) continue;
                if (!Os.readlink("/proc/" + pid + "/exe").contains("/libikernel.so")) continue;
                Os.kill(pid, sig);
                ++n;
            } catch (ErrnoException x) {
                // gone, or not ours
            }
        }
        return n;
    }
}
