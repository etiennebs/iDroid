// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.os.Binder;
import android.os.IBinder;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

/**
 * Runs as Android's shell user, started through Shizuku by SystemBars (app_process with this
 * APK as its class path; none of the app's other classes are used here): turns Android's Home,
 * Recents, notification shade and heads-up alerts off and on again, at the app's word.
 *
 * <p>It calls the status bar service's disable and disable2 (IStatusBarService, as
 * StatusBarManager.disable does for the system's own apps; shell holds STATUS_BAR) with a
 * binder token of its own. StatusBarManagerService keeps the flags in a record per token and
 * links to the token's death (DisableRecord.binderDied clears them), so they cannot outlive this
 * process, however it ends: not with a crash, nor a kill, nor Shizuku stopping. `cmd statusbar
 * send-disable-flag` was not used for that reason: its token (StatusBarShellCommand.sToken)
 * lives in system_server, so its flags stay until someone clears them.
 *
 * <p>This process in turn does not outlive the app: it ends when its standard input closes
 * (the app's end of the pipe, which the kernel closes when the app's process dies, however it
 * dies; or Shizuku's server dying), when the app's process is gone from /proc (checked every
 * few seconds, for the case where neither came), and Shizuku's server destroys it when the
 * app's process dies (RemoteProcessHolder). At its start it kills any other of its kind, so
 * there is never more than one.
 *
 * <p>Protocol, a line at a time: "on" or "off" in; "ready", then "ok on", "ok off" or
 * "err ..." out.
 */
public final class SystemBarsHelper {
    /** The process's name (app_process --nice-name), how other instances are found. */
    static final String NAME = "idroid-sysbars";

    // android.app.StatusBarManager (View.STATUS_BAR_DISABLE_*), the AOSP values.
    private static final int DISABLE_EXPAND = 0x00010000;               // notification shade
    private static final int DISABLE_NOTIFICATION_ALERTS = 0x00040000;  // heads-up and their sounds
    private static final int DISABLE_HOME = 0x00200000;
    private static final int DISABLE_RECENT = 0x01000000;
    private static final int DISABLE_SEARCH = 0x02000000;
    private static final int DISABLE2_QUICK_SETTINGS = 1;
    private static final int DISABLE2_NOTIFICATION_SHADE = 1 << 2;
    /**
     * Home and Recents both off is what stops the launcher's swipe up (Launcher3's
     * RecentsAnimationDeviceState.canStartAnyGesture) and hides the gesture handle
     * (NavigationBarView). Back is not here: in gesture navigation it is iOS's (MainActivity
     * maps the left edge to iOS's back swipe and the right to iOS's Home), and its flag does not
     * stop the gesture anyway (EdgeBackGestureHandler ignores it).
     */
    static final int FLAGS1 = DISABLE_EXPAND | DISABLE_NOTIFICATION_ALERTS | DISABLE_HOME | DISABLE_RECENT
            | DISABLE_SEARCH;
    static final int FLAGS2 = DISABLE2_QUICK_SETTINGS | DISABLE2_NOTIFICATION_SHADE;
    /** The package the records are kept under: shell's own, the caller's uid. */
    private static final String PACKAGE = "com.android.shell";
    private static final long WATCH_MS = 5000;

    private SystemBarsHelper() {}

    /** args: the app's pid and its process name. */
    public static void main(String[] args) {
        System.setErr(new PrintStream(new OutputStream() {  // nobody reads it: it must not fill up
            @Override public void write(int b) {}
            @Override public void write(byte[] b, int off, int len) {}
        }));
        PrintStream out = System.out;
        int owner;
        String ownerName;
        try {
            owner = Integer.parseInt(args[0]);
            ownerName = args[1];
        } catch (RuntimeException e) {
            out.println("err usage: pid name");
            out.flush();
            return;
        }
        killOthers();
        Object service;
        Method disable, disable2;
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder b = (IBinder) sm.getMethod("getService", String.class).invoke(null, "statusbar");
            if (b == null) throw new IllegalStateException("no statusbar service");
            Class<?> stub = Class.forName("com.android.internal.statusbar.IStatusBarService$Stub");
            service = stub.getMethod("asInterface", IBinder.class).invoke(null, b);
            Class<?> itf = Class.forName("com.android.internal.statusbar.IStatusBarService");
            disable = itf.getMethod("disable", int.class, IBinder.class, String.class);
            disable2 = itf.getMethod("disable2", int.class, IBinder.class, String.class);
        } catch (Throwable t) {
            out.println("err " + describe(t));
            out.flush();
            return;
        }
        // The flags' owner: when this process ends, the system's record of them goes with it.
        IBinder token = new Binder();
        Thread watch = new Thread(() -> {
            while (alive(owner, ownerName)) {
                try {
                    Thread.sleep(WATCH_MS);
                } catch (InterruptedException e) {
                    return;
                }
            }
            set(service, disable, disable2, token, false);
            System.exit(0);
        }, "owner-watch");
        watch.setDaemon(true);
        watch.start();
        out.println("ready");
        out.flush();
        try {
            BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            for (String line; (line = in.readLine()) != null; ) {
                line = line.trim();
                if (!line.equals("on") && !line.equals("off")) continue;
                String error = set(service, disable, disable2, token, line.equals("on"));
                out.println(error == null ? "ok " + line : "err " + error);
                out.flush();
            }
        } catch (IOException e) {
            // the app is gone
        }
        set(service, disable, disable2, token, false);
        System.exit(0);
    }

    /** null, or what went wrong. */
    private static String set(Object service, Method disable, Method disable2, IBinder token, boolean on) {
        try {
            disable.invoke(service, on ? FLAGS1 : 0, token, PACKAGE);
            disable2.invoke(service, on ? FLAGS2 : 0, token, PACKAGE);
            return null;
        } catch (Throwable t) {
            return describe(t);
        }
    }

    private static String describe(Throwable t) {
        if (t instanceof InvocationTargetException && t.getCause() != null) t = t.getCause();
        return String.valueOf(t).replace('\n', ' ');
    }

    /** The app's process, and not another that has its pid since. */
    private static boolean alive(int pid, String name) {
        String cmdline = cmdline(pid);
        return cmdline != null && cmdline.equals(name);
    }

    private static void killOthers() {
        int self = android.os.Process.myPid();
        String[] names = new File("/proc").list();
        if (names == null) return;
        for (String n : names) {
            if (n.isEmpty() || n.charAt(0) < '0' || n.charAt(0) > '9') continue;
            int pid;
            try {
                pid = Integer.parseInt(n);
            } catch (NumberFormatException e) {
                continue;
            }
            if (pid != self && NAME.equals(cmdline(pid))) android.os.Process.killProcess(pid);
        }
    }

    /** The process's argv[0], or null if there is no such process (or it cannot be read). */
    private static String cmdline(int pid) {
        try (FileInputStream in = new FileInputStream("/proc/" + pid + "/cmdline")) {
            byte[] buf = new byte[128];
            int n = in.read(buf);
            if (n <= 0) return null;
            int end = 0;
            while (end < n && buf[end] != 0) end++;
            return new String(buf, 0, end, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }
}
