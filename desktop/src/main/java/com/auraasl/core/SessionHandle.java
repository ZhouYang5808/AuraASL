package com.auraasl.core;

import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;

/** PTY 会话句柄：session id + 跨进程传递的 master fd */
public class SessionHandle implements Parcelable {
    public final int id;
    public final ParcelFileDescriptor fd;

    public SessionHandle(int id, ParcelFileDescriptor fd) {
        this.id = id;
        this.fd = fd;
    }

    protected SessionHandle(Parcel in) {
        id = in.readInt();
        fd = in.readParcelable(ParcelFileDescriptor.class.getClassLoader());
    }

    @Override
    public void writeToParcel(Parcel out, int flags) {
        out.writeInt(id);
        out.writeParcelable(fd, flags);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<SessionHandle> CREATOR = new Creator<SessionHandle>() {
        @Override
        public SessionHandle createFromParcel(Parcel in) {
            return new SessionHandle(in);
        }

        @Override
        public SessionHandle[] newArray(int size) {
            return new SessionHandle[size];
        }
    };
}
