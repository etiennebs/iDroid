// SPDX-License-Identifier: GPL-3.0-or-later

package moe.shizuku.api;

import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;

/**
 * The parcel Shizuku hands its binder in. Its class name is part of Shizuku's protocol (the
 * server writes it into the Bundle it passes to {@code <package>.shizuku}'s call), so it must
 * have this name here; its contents are one strong binder. Written from Shizuku's published
 * interface (github.com/RikkaApps/Shizuku-API), not copied from it.
 */
public final class BinderContainer implements Parcelable {
    public final IBinder binder;

    public BinderContainer(IBinder binder) { this.binder = binder; }

    private BinderContainer(Parcel in) { binder = in.readStrongBinder(); }

    @Override public int describeContents() { return 0; }

    @Override public void writeToParcel(Parcel dest, int flags) { dest.writeStrongBinder(binder); }

    public static final Creator<BinderContainer> CREATOR = new Creator<BinderContainer>() {
        @Override public BinderContainer createFromParcel(Parcel source) { return new BinderContainer(source); }
        @Override public BinderContainer[] newArray(int size) { return new BinderContainer[size]; }
    };
}
