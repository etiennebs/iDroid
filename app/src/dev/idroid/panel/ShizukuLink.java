// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A minimal client of Shizuku (API 13), the user-installed service that runs as Android's shell
 * user and lets an app it was granted to use what `adb shell` may. Written from Shizuku's
 * published AIDL (github.com/RikkaApps/Shizuku-API), whose transaction ids are explicit there
 * (an AIDL id N is transaction N + 1), so no Shizuku library is bundled and no Gradle needed.
 *
 * iDroid uses it for one thing: the shell's `cmd statusbar send-disable-flag`, which turns off
 * the notification shade and the Home and Recents gestures while iOS is in front
 * (GestureGuard). Nothing else is run, and nothing persists past `send-disable-flag` with no
 * flags (which GestureGuard sends on every way out, and a watchdog sends if the app is killed).
 */
final class ShizukuLink {
    static final String MANAGER = "moe.shizuku.privileged.api";
    private static final String TAG = "iDroid";
    private static final String SERVICE = "moe.shizuku.server.IShizukuService";
    private static final String APPLICATION = "moe.shizuku.server.IShizukuApplication";
    private static final String PROCESS = "moe.shizuku.server.IRemoteProcess";
    // IShizukuService ids (+1): getVersion = 2, getUid = 3, newProcess = 7,
    // requestPermission = 14, checkSelfPermission = 15, attachApplication = 17.
    private static final int GET_VERSION = 3, GET_UID = 4, NEW_PROCESS = 8, REQUEST_PERMISSION = 15,
            CHECK_SELF_PERMISSION = 16, ATTACH_APPLICATION = 18;
    // IRemoteProcess has no explicit ids: exitValue, destroy and waitForTimeout are its
    // fifth, sixth and eighth methods.
    private static final int PROCESS_EXIT_VALUE = 5, PROCESS_DESTROY = 6, PROCESS_WAIT_FOR_TIMEOUT = 8;
    // IShizukuApplication: bindApplication = 1, dispatchRequestPermissionResult = 2.
    private static final int BIND_APPLICATION = 2, PERMISSION_RESULT = 3;
    static final int API = 13;

    /** Told on the main thread when Shizuku comes, goes, or the permission changes. */
    interface Listener { void shizukuChanged(); }

    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static volatile IBinder binder;
    private static volatile boolean granted;
    private static volatile int serverUid = -1;

    private ShizukuLink() { }

    // What the server calls back on: its reply to attachApplication, and the answer to a request.
    private static final Binder APP = new Binder() {
        { attachInterface(null, APPLICATION); }

        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code != BIND_APPLICATION && code != PERMISSION_RESULT) {
                if (code == 10001 && reply != null) {  // showPermissionConfirmation: Sui's only
                    data.enforceInterface(APPLICATION);
                    reply.writeNoException();
                    return true;
                }
                return super.onTransact(code, data, reply, flags);
            }
            data.enforceInterface(APPLICATION);
            if (code == PERMISSION_RESULT) data.readInt();  // our request code
            Bundle b = data.readInt() != 0 ? Bundle.CREATOR.createFromParcel(data) : null;
            if (b != null) {
                if (code == BIND_APPLICATION) {
                    granted = b.getBoolean("shizuku:attach-reply-permission-granted", false);
                    serverUid = b.getInt("shizuku:attach-reply-uid", serverUid);
                } else {
                    granted = b.getBoolean("shizuku:request-permission-reply-allowed", false);
                }
            }
            changed();
            return true;
        }
    };

    static void addListener(Listener l) { listeners.addIfAbsent(l); }
    static void removeListener(Listener l) { listeners.remove(l); }

    private static void changed() {
        main.post(() -> { for (Listener l : listeners) l.shizukuChanged(); });
    }

    /** From ShizukuProvider, on a binder thread. */
    static void onBinder(IBinder b, Context context) {
        if (b == null || !b.pingBinder()) return;
        synchronized (ShizukuLink.class) {
            if (binder != null && binder.pingBinder()) return;
            binder = b;
        }
        try {
            b.linkToDeath(() -> {
                synchronized (ShizukuLink.class) {
                    if (binder == b) { binder = null; granted = false; serverUid = -1; }
                }
                changed();
            }, 0);
            attach(b, context.getPackageName());
            granted = callBoolean(CHECK_SELF_PERMISSION);
            serverUid = callInt(GET_UID);
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "Shizuku: cannot attach", e);
        }
        changed();
    }

    private static void attach(IBinder b, String packageName) throws RemoteException {
        Bundle args = new Bundle();
        args.putInt("shizuku:attach-api-version", API);
        args.putString("shizuku:attach-package-name", packageName);
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SERVICE);
            data.writeStrongBinder(APP);
            data.writeInt(1);
            args.writeToParcel(data, 0);
            b.transact(ATTACH_APPLICATION, data, reply, 0);
            reply.readException();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    enum State { NOT_INSTALLED, NOT_RUNNING, NO_PERMISSION, READY }

    static State state(Context c) {
        IBinder b = binder;
        if (b != null && b.pingBinder()) return granted ? State.READY : State.NO_PERMISSION;
        try {
            c.getPackageManager().getPackageInfo(MANAGER, 0);
            return State.NOT_RUNNING;
        } catch (PackageManager.NameNotFoundException e) {
            return State.NOT_INSTALLED;
        }
    }

    static boolean ready() {
        IBinder b = binder;
        return b != null && granted && b.pingBinder();
    }

    /** 0 for root, 2000 for shell, -1 unknown. */
    static int serverUid() { return serverUid; }

    /** Shows Shizuku's own consent dialog; the answer comes back through the listeners. */
    static void requestPermission() {
        IBinder b = binder;
        if (b == null) return;
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SERVICE);
            data.writeInt(1);
            b.transact(REQUEST_PERMISSION, data, reply, 0);
            reply.readException();
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "Shizuku: cannot request permission", e);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static int callInt(int code) throws RemoteException {
        IBinder b = binder;
        if (b == null) throw new RemoteException("Shizuku is not running");
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SERVICE);
            b.transact(code, data, reply, 0);
            reply.readException();
            return reply.readInt();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static boolean callBoolean(int code) throws RemoteException { return callInt(code) != 0; }

    static int version() {
        try { return callInt(GET_VERSION); } catch (RemoteException | RuntimeException e) { return -1; }
    }

    /**
     * Runs a command as Shizuku's user and waits at most {@code seconds} for it; its exit
     * status, or -1 (a command still running then is destroyed). Called off the main thread.
     * The command line is fixed by the caller, never taken from iOS or a file.
     */
    static int run(int seconds, String... command) {
        IBinder b = binder;
        if (b == null || !granted) return -1;
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        IBinder process;
        try {
            data.writeInterfaceToken(SERVICE);
            data.writeStringArray(command);
            data.writeStringArray(null);
            data.writeString(null);
            b.transact(NEW_PROCESS, data, reply, 0);
            reply.readException();
            process = reply.readStrongBinder();
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "Shizuku: cannot run " + command[0], e);
            return -1;
        } finally {
            reply.recycle();
            data.recycle();
        }
        if (process == null) return -1;
        try {
            if (processCall(process, PROCESS_WAIT_FOR_TIMEOUT, seconds) == 0) {
                processCall(process, PROCESS_DESTROY, -1);
                Log.w(TAG, "Shizuku: " + command[0] + " timed out");
                return -1;
            }
            return processCall(process, PROCESS_EXIT_VALUE, -1);
        } catch (RemoteException | RuntimeException e) {
            return -1;
        }
    }

    // One IRemoteProcess call; its int (or boolean) reply. waitForTimeout takes a long and the
    // name of a TimeUnit.
    private static int processCall(IBinder process, int code, int seconds) throws RemoteException {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(PROCESS);
            if (code == PROCESS_WAIT_FOR_TIMEOUT) {
                data.writeLong(seconds);
                data.writeString("SECONDS");
            }
            process.transact(code, data, reply, 0);
            reply.readException();
            return code == PROCESS_DESTROY ? 0 : reply.readInt();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }
}
