// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;

import moe.shizuku.api.BinderContainer;

/**
 * Where Shizuku's server hands its binder to iDroid (ShizukuLink): it calls "sendBinder" on the
 * authority dev.idroid.panel.shizuku whenever iDroid's process starts while the server runs,
 * and to every app that asks for its permission when the server itself starts. Exported, as the
 * server runs as shell; guarded by a permission that shell (and the system) hold and no app
 * outside the system image is granted (INTERACT_ACROSS_USERS_FULL, as Shizuku-API's own
 * provider asks for), so nobody else can hand iDroid a binder of their own. The caller is checked
 * again here.
 */
public final class ShizukuProvider extends ContentProvider {
    private static final String SEND_BINDER = "sendBinder";
    private static final String EXTRA_BINDER = "moe.shizuku.privileged.api.intent.extra.BINDER";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    @SuppressWarnings("deprecation")  // getParcelable(String, Class) is Android 13's
    public Bundle call(String method, String arg, Bundle extras) {
        if (!SEND_BINDER.equals(method) || extras == null || !ShizukuLink.trusted(Binder.getCallingUid())) return null;
        extras.setClassLoader(BinderContainer.class.getClassLoader());
        BinderContainer container = extras.getParcelable(EXTRA_BINDER);
        if (container != null && container.binder != null) ShizukuLink.received(getContext(), container.binder);
        return new Bundle();
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
