package com.phonelink.app.sync;

/** One thing the user chose to sync: a folder (everything inside) or a single file. Path is as served by the other phone. */
public final class Sel {
    public final String rel;
    public final boolean dir;

    public Sel(String rel, boolean dir) {
        this.rel = Util.cleanRel(rel);
        this.dir = dir;
    }

    public boolean covers(String p) {
        return p.equals(rel) || (dir && p.startsWith(rel + "/"));
    }

    public boolean covers(Sel o) {
        return covers(o.rel);
    }
}
