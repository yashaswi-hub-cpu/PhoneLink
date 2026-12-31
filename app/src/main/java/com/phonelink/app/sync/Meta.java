package com.phonelink.app.sync;

/** Size + modification time of one file, as seen by one phone. */
public final class Meta {
    public final long size;
    public final long mtime;

    public Meta(long size, long mtime) {
        this.size = size;
        this.mtime = mtime;
    }

    @Override public boolean equals(Object o) {
        return o instanceof Meta && ((Meta) o).size == size && ((Meta) o).mtime == mtime;
    }

    @Override public int hashCode() {
        return Long.hashCode(size) * 31 + Long.hashCode(mtime);
    }

    @Override public String toString() {
        return size + "B@" + mtime;
    }
}
