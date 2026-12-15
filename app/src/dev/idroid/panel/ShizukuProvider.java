// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

import moe.shizuku.api.BinderContainer;

/**
 * Where Shizuku's server delivers its binder ({@code <package>.shizuku}, method
 * {@code sendBinder}) when iDroid comes to the foreground. The manifest guards it with
 * INTERACT_ACROSS_USERS_FULL, which only the system and the shell user (Shizuku's server)
 * hold, so no other app can hand iDroid a binder of its own.
 */
public final class ShizukuProvider extends ContentProvider {
    private static final String EXTRA_BINDER = "moe.shizuku.privileged.api.intent.extra.BINDER";

    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        if (!"sendBinder".equals(method) || extras == null) return null;
        // Root, system or shell only (Shizuku's server runs as root or shell), on top of the
        // manifest's permission.
        int uid = android.os.Binder.getCallingUid();
        if (uid != 0 && uid != android.os.Process.SYSTEM_UID && uid != 2000) return null;  // 2000: shell
        extras.setClassLoader(BinderContainer.class.getClassLoader());
        BinderContainer container = extras.getParcelable(EXTRA_BINDER);
        if (container != null && container.binder != null) ShizukuLink.onBinder(container.binder, getContext());
        return new Bundle();
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
