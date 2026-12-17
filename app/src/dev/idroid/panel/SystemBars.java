// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.util.Log;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Android's Home, Recents, notification shade and heads-up alerts, off while iOS's controls are
 * on (GestureLock), where Shizuku lets iDroid: SystemBarsHelper does it as the shell user, in
 * a process started once through Shizuku and kept for this process's life, told "on" and "off"
 * on its standard input. The flags are held by that process's binder token, so they go with it
 * (SystemBarsHelper explains how it never outlives this process).
 *
 * <p>Main thread API; the helper is started and spoken to on a thread of its own. A helper that
 * fails (an error from the status bar service, or one that ends before it is ready) marks
 * SystemBars failed for this process, and GestureLock goes back to pinning.
 */
final class SystemBars {
    private static final String TAG = "iDroidSystemBars";

    /** Helpers that end on their own after being ready, started again before giving up. */
    private static final int RESTARTS = 3;

    private static Handler worker;          // main thread creates it
    private static volatile boolean wanted; // set on the main thread: the flags are to be on
    private static volatile boolean failed; // the helper cannot do it, on this system
    private static String apk;              // main thread sets it before the worker's first use
    // worker thread
    private static IBinder process;
    private static OutputStream input;
    private static Boolean sent;            // what the helper was last told
    private static int restarts;

    private SystemBars() {}

    /** Shizuku is there and allowed, and nothing has failed. */
    static boolean usable() {
        return !failed && ShizukuLink.active();
    }

    static boolean failed() {
        return failed;
    }

    /** A new Shizuku server: what failed with the last one may work with this one. */
    static void reset() {
        failed = false;
    }

    /** Main thread: Android's controls off (true) or back (false). */
    static void set(Context c, boolean on) {
        if (wanted == on) return;
        wanted = on;
        if (worker == null) {
            if (!on) return;  // never started: nothing to clear
            HandlerThread t = new HandlerThread("idroid-sysbars");
            t.start();
            worker = new Handler(t.getLooper());
            apk = c.getApplicationInfo().sourceDir;
        }
        worker.post(() -> sync(on));
    }

    private static void sync(boolean on) {
        if (process == null) {
            if (!on || failed) return;
            if (!start()) return;
        }
        if (sent != null && sent == on) return;
        try {
            input.write((on ? "on\n" : "off\n").getBytes(StandardCharsets.US_ASCII));
            input.flush();
            sent = on;
        } catch (IOException e) {  // it ended: started again at the next "on"
            Log.w(TAG, "Helper gone", e);
            drop();
            if (on && start()) sync(true);
        }
    }

    private static boolean start() {
        String self = processName();
        String[] cmd = {
            "/system/bin/app_process",
            "-Djava.class.path=" + apk,
            "/system/bin",
            "--nice-name=" + SystemBarsHelper.NAME,
            SystemBarsHelper.class.getName(),
            String.valueOf(android.os.Process.myPid()),
            self,
        };
        IBinder p;
        ParcelFileDescriptor in, out;
        try {
            p = ShizukuLink.newProcess(cmd);
            if (p == null) throw new RemoteException("no process");
            in = ShizukuLink.processInput(p);
            out = ShizukuLink.processOutput(p);
            if (in == null || out == null) throw new RemoteException("no pipes");
        } catch (RemoteException | RuntimeException e) {  // SecurityException: no longer allowed
            Log.w(TAG, "Cannot start the helper", e);
            return false;
        }
        process = p;
        input = new ParcelFileDescriptor.AutoCloseOutputStream(in);
        sent = null;
        Thread reader = new Thread(() -> read(p, out), "idroid-sysbars-out");
        reader.setDaemon(true);
        reader.start();
        Log.i(TAG, "Helper started");
        return true;
    }

    /** The helper's answers, until it ends. */
    private static void read(IBinder p, ParcelFileDescriptor out) {
        boolean ready = false;
        String error = null;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new ParcelFileDescriptor.AutoCloseInputStream(out), StandardCharsets.UTF_8))) {
            for (String line; (line = r.readLine()) != null; ) {
                if (line.equals("ready")) {
                    ready = true;
                } else if (line.startsWith("err")) {
                    error = line;
                    break;
                } else if (line.startsWith("ok")) {
                    Log.i(TAG, "Android's controls " + (line.equals("ok on") ? "off" : "back"));
                }
            }
        } catch (IOException e) {
            // ended
        }
        if (error != null || !ready) {
            Log.w(TAG, "Helper failed: " + (error != null ? error : "ended before it was ready"));
            failed = true;
            ShizukuLink.destroyProcess(p);
            ShizukuLink.notifyChanged();
        } else {
            Log.i(TAG, "Helper ended");
        }
        worker.post(() -> {
            if (process != p) return;
            drop();
            // Ended under the flags (killed, or Shizuku's server restarted): again, a few times.
            if (!failed && restarts < RESTARTS && wanted && ShizukuLink.active()) {
                restarts++;
                sync(true);
            }
        });
    }

    private static void drop() {
        if (input != null) {
            try {
                input.close();
            } catch (IOException e) {
                // closed
            }
        }
        process = null;
        input = null;
        sent = null;
    }

    /** This process's name (as /proc/PID/cmdline has it), which the helper watches for. */
    private static String processName() {
        try (FileInputStream in = new FileInputStream("/proc/self/cmdline")) {
            byte[] buf = new byte[128];
            int n = in.read(buf);
            int end = 0;
            while (end < n && buf[end] != 0) end++;
            if (end > 0) return new String(buf, 0, end, StandardCharsets.UTF_8);
        } catch (IOException e) {
            // below
        }
        return "dev.idroid.panel";
    }
}
