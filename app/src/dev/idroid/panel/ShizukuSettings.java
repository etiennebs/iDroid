// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Settings' Shizuku row, under "Keep swipes in iOS" (GestureLock): where Shizuku stands for
 * iDroid, kept current while shown, and a tap that takes the next step (get it, start it,
 * allow iDroid).
 */
final class ShizukuSettings {
    private static final String DOWNLOAD = "https://shizuku.rikka.app/download/";

    private ShizukuSettings() {}

    static void row(Activity a, Ui ui, LinearLayout group) {
        TextView detail = ui.row(group, a.getString(R.string.settings_shizuku), summary(a),
                R.string.settings_shizuku_help, v -> tap(a));
        if (detail == null) return;
        Runnable refresh = () -> detail.setText(summary(a));
        // Back from Shizuku's app or the store: installed or started meanwhile.
        ViewTreeObserver.OnWindowFocusChangeListener focus = hasFocus -> {
            if (hasFocus) refresh.run();
        };
        View.OnAttachStateChangeListener attach = new View.OnAttachStateChangeListener() {
            private ViewTreeObserver observer;

            @Override
            public void onViewAttachedToWindow(View v) {
                ShizukuLink.addListener(refresh);
                observer = v.getViewTreeObserver();
                observer.addOnWindowFocusChangeListener(focus);
                refresh.run();
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                ShizukuLink.removeListener(refresh);
                if (observer != null && observer.isAlive()) observer.removeOnWindowFocusChangeListener(focus);
                observer = null;
            }
        };
        detail.addOnAttachStateChangeListener(attach);
        if (detail.isAttachedToWindow()) attach.onViewAttachedToWindow(detail);
    }

    private static String summary(Activity a) {
        switch (ShizukuLink.status(a)) {
            case MISSING: return a.getString(R.string.settings_shizuku_missing);
            case STOPPED: return a.getString(R.string.settings_shizuku_stopped);
            case OLD: return a.getString(R.string.settings_shizuku_old);
            case ASK: return a.getString(R.string.settings_shizuku_ask);
            default:
                return a.getString(SystemBars.failed() ? R.string.settings_shizuku_failed : R.string.settings_shizuku_active);
        }
    }

    private static void tap(Activity a) {
        switch (ShizukuLink.status(a)) {
            case MISSING:
                start(a, new Intent(Intent.ACTION_VIEW, Uri.parse(DOWNLOAD)));
                break;
            case ASK:
                // Shizuku's own dialog; the answer comes back through ShizukuLink's listeners.
                new Thread(ShizukuLink::requestPermission, "shizuku-ask").start();
                break;
            default: {  // start it, update it, or manage what it allows
                Intent open = a.getPackageManager().getLaunchIntentForPackage(ShizukuLink.PACKAGE);
                if (open != null) start(a, open);
                break;
            }
        }
    }

    private static void start(Activity a, Intent intent) {
        try {
            a.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException e) {
            // nothing to open it with
        }
    }
}
