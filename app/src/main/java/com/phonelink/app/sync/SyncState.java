package com.phonelink.app.sync;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Everything remembered between syncs for one other phone: what is selected, what both sides looked like
 * at the last successful sync (the "base"), and what the last run reported. One file, replaced atomically.
 */
public final class SyncState {
    public static final class Base {
        public final Meta local;
        public final Meta remote;

        public Base(Meta local, Meta remote) {
            this.local = local;
            this.remote = remote;
        }
    }

    public String localBase = "";
    public final List<Sel> sels = new ArrayList<>();
    public final Map<String, Base> base = new TreeMap<>();
    public long lastOk;           // last run that finished with no error
    public long lastTry;          // last run of any kind
    public String lastNote = "";  // e.g. "Other phone not reachable"
    public final Map<String, String> errors = new TreeMap<>();
    public final List<String> conflicts = new ArrayList<>();   // conflict copies, until the user clears them
    public final List<String> held = new ArrayList<>();        // deletions waiting for approval

    /** Adds a selection. Returns false if something already selected covers it. Narrower selections it covers are dropped. */
    public boolean addSelection(Sel s) {
        for (Sel o : sels) if (o.covers(s)) return false;
        for (int i = sels.size() - 1; i >= 0; i--) if (s.covers(sels.get(i))) sels.remove(i);
        sels.add(s);
        return true;
    }

    /** Stops syncing it. The local copy stays where it is. */
    public void removeSelection(String rel) {
        for (int i = sels.size() - 1; i >= 0; i--) {
            if (sels.get(i).rel.equals(rel)) {
                Sel s = sels.remove(i);
                base.keySet().removeIf(s::covers);
            }
        }
    }

    public boolean hasBaseUnder(Sel s) {
        for (String p : base.keySet()) if (s.covers(p)) return true;
        return false;
    }

    public int baseCount(Sel s) {
        int n = 0;
        for (String p : base.keySet()) if (s.covers(p)) n++;
        return n;
    }

    // ---------- file format: one line per record, tab separated, text URL-encoded ----------
    public void save(File f) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        File dir = f.getParentFile();
        if (dir != null) dir.mkdirs();
        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), "UTF-8")) {
            w.write("V\t1\n");
            w.write("L\t" + Util.enc(localBase) + "\n");
            w.write("T\t" + lastOk + "\t" + lastTry + "\t" + Util.enc(lastNote) + "\n");
            for (Sel s : sels) w.write("S\t" + (s.dir ? "d" : "f") + "\t" + Util.enc(s.rel) + "\n");
            for (Map.Entry<String, Base> e : base.entrySet()) {
                Base b = e.getValue();
                w.write("B\t" + Util.enc(e.getKey()) + "\t" + b.local.size + "\t" + b.local.mtime + "\t" +
                        b.remote.size + "\t" + b.remote.mtime + "\n");
            }
            for (Map.Entry<String, String> e : errors.entrySet())
                w.write("E\t" + Util.enc(e.getKey()) + "\t" + Util.enc(e.getValue()) + "\n");
            for (String c : conflicts) w.write("C\t" + Util.enc(c) + "\n");
            for (String h : held) w.write("H\t" + Util.enc(h) + "\n");
        }
        if (f.exists() && !f.delete()) throw new IOException("Cannot replace " + f);
        if (!tmp.renameTo(f)) throw new IOException("Cannot write " + f);
    }

    public static SyncState load(File f) {
        SyncState st = new SyncState();
        File src = f;
        if (!f.exists() && new File(f.getPath() + ".tmp").exists()) src = new File(f.getPath() + ".tmp");   // crash between delete and rename
        if (!src.exists()) return st;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(src), "UTF-8"))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] p = line.split("\t", -1);
                try {
                    switch (p[0]) {
                        case "L": st.localBase = Util.dec(p[1]); break;
                        case "T":
                            st.lastOk = Long.parseLong(p[1]);
                            st.lastTry = Long.parseLong(p[2]);
                            st.lastNote = p.length > 3 ? Util.dec(p[3]) : "";
                            break;
                        case "S": st.sels.add(new Sel(Util.dec(p[2]), p[1].equals("d"))); break;
                        case "B":
                            st.base.put(Util.dec(p[1]), new Base(
                                    new Meta(Long.parseLong(p[2]), Long.parseLong(p[3])),
                                    new Meta(Long.parseLong(p[4]), Long.parseLong(p[5]))));
                            break;
                        case "E": st.errors.put(Util.dec(p[1]), Util.dec(p[2])); break;
                        case "C": st.conflicts.add(Util.dec(p[1])); break;
                        case "H": st.held.add(Util.dec(p[1])); break;
                        default: break;
                    }
                } catch (RuntimeException badLine) {
                    // a damaged line is skipped; a missing base entry only means "treat as new" (never a delete)
                }
            }
        } catch (IOException e) {
            return st;
        }
        return st;
    }
}
