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
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * The smallest client of Shizuku (https://shizuku.rikka.app/) that iDroid needs: Shizuku runs a
 * server as Android's shell user (started by the user over Wireless debugging), and an app the
 * user allows may have it start processes as that user. iDroid uses it for one thing,
 * SystemBars: turning Android's Home, Recents and notification shade off while iOS's controls
 * are on, which no app may do by itself.
 *
 * <p>No Shizuku library: its binder protocol is spoken directly with Parcels. The descriptors,
 * transaction numbers and bundle keys below are Shizuku-API's (MIT,
 * https://github.com/RikkaApps/Shizuku-API at commit 5ab1d6f844ca6d24fff691bdaa3bc44c308ce1ca):
 * aidl/src/main/aidl/moe/shizuku/server/{IShizukuService,IShizukuApplication,IRemoteProcess}.aidl
 * (an AIDL method numbered n is transaction n + 1; IRemoteProcess's are unnumbered, so 1, 2, 3
 * in order) and shared/src/main/java/rikka/shizuku/ShizukuApiConstants.java. The server hands
 * its binder over through ShizukuProvider (authority dev.idroid.panel.shizuku), in a
 * moe.shizuku.api.BinderContainer, to apps that request the permission
 * moe.shizuku.manager.permission.API_V23 (AndroidManifest.xml).
 *
 * <p>State changes (the binder came or died, the user's answer) are told to the listeners on
 * the main thread.
 */
final class ShizukuLink {
    private static final String TAG = "iDroidShizuku";
    /** Shizuku's manager app, which starts the server and asks the user for permission. */
    static final String PACKAGE = "moe.shizuku.privileged.api";

    private static final String SERVICE = "moe.shizuku.server.IShizukuService";
    private static final String APPLICATION = "moe.shizuku.server.IShizukuApplication";
    private static final String PROCESS = "moe.shizuku.server.IRemoteProcess";
    // IShizukuService
    private static final int NEW_PROCESS = 7 + 1;
    private static final int REQUEST_PERMISSION = 14 + 1;
    private static final int ATTACH_APPLICATION = 17 + 1;  // server version 13 and later
    // IShizukuApplication
    private static final int BIND_APPLICATION = 1 + 1;
    private static final int PERMISSION_RESULT = 2 + 1;
    private static final int SHOW_PERMISSION_CONFIRMATION = 10000 + 1;  // Sui's alone
    // IRemoteProcess
    private static final int GET_OUTPUT_STREAM = 1;
    private static final int GET_INPUT_STREAM = 2;
    private static final int DESTROY = 6;
    /** The protocol version this client speaks (ShizukuApiConstants.SERVER_VERSION). */
    private static final int API_VERSION = 13;

    enum Status {
        /** Shizuku's app is not installed. */
        MISSING,
        /** Installed, but its server is not running (or has not reached iDroid yet). */
        STOPPED,
        /** A server older than version 13, which this client does not speak to. */
        OLD,
        /** Running; iDroid is not allowed yet. */
        ASK,
        /** Running and iDroid allowed. */
        ACTIVE
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final List<Runnable> LISTENERS = new ArrayList<>();  // main thread

    private static String packageName;
    private static volatile IBinder binder;    // the server's, while alive
    private static volatile boolean bound;     // the server answered the attach
    private static volatile boolean granted;   // iDroid is allowed
    private static volatile boolean tooOld;    // the server does not know the attach of version 13

    private ShizukuLink() {}

    /** What the server calls back: its answer to the attach, and the user's to a request. */
    private static final Binder APP = new Binder() {
        {
            attachInterface(null, APPLICATION);
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code != INTERFACE_TRANSACTION && !trusted(Binder.getCallingUid())) return false;
            switch (code) {
                case BIND_APPLICATION: {
                    data.enforceInterface(APPLICATION);
                    Bundle b = readBundle(data);
                    granted = b != null && b.getBoolean("shizuku:attach-reply-permission-granted", false);
                    bound = true;
                    Log.i(TAG, "Attached to Shizuku " + (b != null ? b.getInt("shizuku:attach-reply-version", -1) : -1)
                            + (granted ? ", allowed" : ", not allowed yet"));
                    notifyChanged();
                    return true;
                }
                case PERMISSION_RESULT: {
                    data.enforceInterface(APPLICATION);
                    data.readInt();  // the request's code
                    Bundle b = readBundle(data);
                    granted = b != null && b.getBoolean("shizuku:request-permission-reply-allowed", false);
                    Log.i(TAG, granted ? "Shizuku allowed" : "Shizuku not allowed");
                    notifyChanged();
                    return true;
                }
                case SHOW_PERMISSION_CONFIRMATION:
                    data.enforceInterface(APPLICATION);
                    if (reply != null) reply.writeNoException();
                    return true;
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        }
    };

    /** Root (Shizuku started with root), system (Sui) or shell (Shizuku over adb). */
    static boolean trusted(int uid) {
        return uid == 0 || uid == 1000 || uid == 2000;
    }

    static void addListener(Runnable r) {
        LISTENERS.add(r);
    }

    static void removeListener(Runnable r) {
        LISTENERS.remove(r);
    }

    /** Tells the listeners, on the main thread. */
    static void notifyChanged() {
        MAIN.post(() -> {
            for (Runnable r : new ArrayList<>(LISTENERS)) r.run();
        });
    }

    static boolean installed(Context c) {
        try {
            c.getPackageManager().getPackageInfo(PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    static Status status(Context c) {
        IBinder b = binder;
        if (b == null || !b.isBinderAlive()) return installed(c) ? Status.STOPPED : Status.MISSING;
        if (tooOld) return Status.OLD;
        if (!bound) return Status.STOPPED;
        return granted ? Status.ACTIVE : Status.ASK;
    }

    /** The server is there and iDroid may use it. */
    static boolean active() {
        IBinder b = binder;
        return b != null && b.isBinderAlive() && bound && granted;
    }

    /** ShizukuProvider, on a binder thread: the server's binder. */
    static void received(Context c, IBinder b) {
        synchronized (ShizukuLink.class) {
            IBinder current = binder;
            if (current != null && current.isBinderAlive()) return;  // sent again, as it is on every start of ours
            packageName = c.getPackageName();
            SystemBars.reset();
            binder = b;
            bound = granted = tooOld = false;
            try {
                b.linkToDeath(() -> {
                    Log.i(TAG, "Shizuku's server is gone");
                    synchronized (ShizukuLink.class) {
                        if (binder != b) return;  // an earlier server's
                        binder = null;
                        bound = granted = tooOld = false;
                    }
                    notifyChanged();
                }, 0);
            } catch (RemoteException e) {
                binder = null;
                return;
            }
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            Bundle args = new Bundle();
            args.putInt("shizuku:attach-api-version", API_VERSION);
            args.putString("shizuku:attach-package-name", packageName);
            data.writeInterfaceToken(SERVICE);
            data.writeStrongBinder(APP);
            data.writeInt(1);
            args.writeToParcel(data, 0);
            if (!b.transact(ATTACH_APPLICATION, data, reply, 0)) {
                tooOld = true;
                Log.w(TAG, "Shizuku's server is older than version 13");
            } else {
                reply.readException();  // the answer comes as BIND_APPLICATION
            }
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "Cannot attach to Shizuku", e);
        } finally {
            reply.recycle();
            data.recycle();
        }
        notifyChanged();
    }

    /** Shizuku's own dialog asks the user; the answer comes to the listeners. */
    static void requestPermission() {
        IBinder b = binder;
        if (b == null) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SERVICE);
            data.writeInt(0);
            b.transact(REQUEST_PERMISSION, data, reply, 0);
            reply.readException();
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "Cannot ask Shizuku", e);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /**
     * Starts cmd as Shizuku's user (shell) with the server's environment; its IRemoteProcess.
     * The server ends the process (Process.destroy) when this app's process dies.
     */
    static IBinder newProcess(String[] cmd) throws RemoteException {
        IBinder b = binder;
        if (b == null) throw new RemoteException("Shizuku is not running");
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SERVICE);
            data.writeStringArray(cmd);
            data.writeStringArray(null);  // the server's environment (app_process needs its BOOTCLASSPATH and roots)
            data.writeString(null);
            b.transact(NEW_PROCESS, data, reply, 0);
            reply.readException();
            return reply.readStrongBinder();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** The process's standard input (to write to). */
    static ParcelFileDescriptor processInput(IBinder process) throws RemoteException {
        return processStream(process, GET_OUTPUT_STREAM);
    }

    /** The process's standard output (to read from). */
    static ParcelFileDescriptor processOutput(IBinder process) throws RemoteException {
        return processStream(process, GET_INPUT_STREAM);
    }

    private static ParcelFileDescriptor processStream(IBinder process, int code) throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(PROCESS);
            process.transact(code, data, reply, 0);
            reply.readException();
            return reply.readInt() != 0 ? ParcelFileDescriptor.CREATOR.createFromParcel(reply) : null;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    static void destroyProcess(IBinder process) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(PROCESS);
            process.transact(DESTROY, data, reply, 0);
            reply.readException();
        } catch (RemoteException | RuntimeException e) {
            // gone already
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static Bundle readBundle(Parcel p) {
        return p.readInt() != 0 ? Bundle.CREATOR.createFromParcel(p) : null;
    }
}
