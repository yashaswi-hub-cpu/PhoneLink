package com.phonelink.app.sync;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Two-way sync of the selected files between this phone and one other phone.
 * Rule for every file: compare the two current states with the state at the last successful sync.
 * Nothing is overwritten or deleted outright: replaced and deleted files go to a trash folder, and
 * edits on both sides are both kept.
 */
public final class SyncEngine {
    public interface Listener {
        void progress(String verb, String path, long done, long total);

        boolean cancelled();
    }

    public static final class Result {
        public boolean offline;
        public boolean cancelled;
        public String note = "";
        public int up, down, moved, trashed, adopted;
        public final List<String> conflicts = new ArrayList<>();
        public final List<String> held = new ArrayList<>();
        public final Map<String, String> errors = new TreeMap<>();
    }

    public static final class Pending {
        public final String kind;   // new | modified | deleted | renamed | error
        public final String path;

        Pending(String kind, String path) {
            this.kind = kind;
            this.path = path;
        }
    }

    enum Kind { MOVE_REMOTE, MOVE_LOCAL, BOTH, UPLOAD, DOWNLOAD, TRASH_REMOTE, TRASH_LOCAL, FORGET }

    static final class Op {
        final Kind kind;
        final String path;
        final String to;

        Op(Kind kind, String path, String to) {
            this.kind = kind;
            this.path = path;
            this.to = to;
        }
    }

    static final int CHUNK = 4 << 20;          // upload piece
    static final long HASH_MAX = 64L << 20;    // files up to this size are checked with SHA-256 after upload
    static final int MIN_DELETE_LIMIT = 5;

    private final LocalFs local;
    private final RemoteApi remote;
    private final SyncState st;
    private final File stateFile;
    private final String localName;
    private final String remoteName;
    private final Listener ls;
    private long lastSave;

    public SyncEngine(LocalFs local, RemoteApi remote, SyncState st, File stateFile,
                      String localName, String remoteName, Listener ls) {
        this.local = local;
        this.remote = remote;
        this.st = st;
        this.stateFile = stateFile;
        this.localName = localName;
        this.remoteName = remoteName;
        this.ls = ls;
    }

    // ================= run =================
    public Result run(boolean approveDeletes) {
        Result res = new Result();
        st.lastTry = System.currentTimeMillis();
        try {
            if (!remote.ping()) {
                res.offline = true;
                res.note = "Other phone not reachable";
            } else {
                local.purgeTrash();
                for (Sel sel : new ArrayList<>(st.sels)) {
                    if (ls.cancelled()) {
                        res.cancelled = true;
                        break;
                    }
                    syncSelection(sel, approveDeletes, res);
                    if (res.offline) break;
                }
            }
        } catch (RuntimeException e) {
            res.errors.put("(internal)", String.valueOf(e));
        }
        finish(res);
        return res;
    }

    private void finish(Result res) {
        st.errors.clear();
        st.errors.putAll(res.errors);
        st.held.clear();
        st.held.addAll(res.held);
        for (String c : res.conflicts) if (!st.conflicts.contains(c)) st.conflicts.add(c);
        st.lastNote = res.offline ? res.note : (res.cancelled ? "Stopped" : "");
        if (!res.offline && !res.cancelled && res.errors.isEmpty()) st.lastOk = System.currentTimeMillis();
        save(true);
    }

    private void save(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastSave < 2000) return;
        lastSave = now;
        try {
            st.save(stateFile);
        } catch (IOException e) {
            // keep going: the next save will try again; the worst case is a repeated (safe) comparison
        }
    }

    private void syncSelection(Sel sel, boolean approve, Result res) {
        for (int pass = 0; pass < 3; pass++) {
            Map<String, Meta> L;
            Map<String, Meta> R;
            try {
                if (sel.dir && !local.file(sel.rel).isDirectory() && st.hasBaseUnder(sel))
                    throw new IOException("Local folder is missing (storage not available?). Restore it or stop syncing it.");
                L = local.scan(sel);
            } catch (IOException e) {
                res.errors.put(sel.rel, msg(e));
                return;
            }
            try {
                R = remote.tree(sel.rel);
            } catch (RemoteApi.NotFound e) {
                if (sel.dir) {
                    res.errors.put(sel.rel, "Folder not found on the other phone");
                    return;
                }
                R = new TreeMap<>();   // a selected single file that is gone there: a real deletion
            } catch (IOException e) {
                if (!remote.ping()) {
                    res.offline = true;
                    res.note = "Connection lost";
                } else {
                    res.errors.put(sel.rel, "Cannot list the other phone: " + msg(e));
                }
                return;
            }
            List<Op> ops = plan(sel, L, R, st.base);

            // safeguard: a big batch of deletions is held until the user approves it
            int dels = 0;
            for (Op o : ops) if (o.kind == Kind.TRASH_LOCAL || o.kind == Kind.TRASH_REMOTE) dels++;
            if (!approve && dels > Math.max(MIN_DELETE_LIMIT, st.baseCount(sel) / 4)) {
                List<Op> keep = new ArrayList<>();
                for (Op o : ops) {
                    if (o.kind == Kind.TRASH_LOCAL || o.kind == Kind.TRASH_REMOTE) res.held.add(o.path);
                    else keep.add(o);
                }
                ops = keep;
            }
            if (ops.isEmpty()) return;
            boolean again = execute(ops, L, R, res);
            if (!again || res.offline || res.cancelled) return;
        }
    }

    // ================= plan (no I/O) =================
    static List<Op> plan(Sel sel, Map<String, Meta> L, Map<String, Meta> R, Map<String, SyncState.Base> allBase) {
        Map<String, SyncState.Base> B = new TreeMap<>();
        for (Map.Entry<String, SyncState.Base> e : allBase.entrySet()) if (sel.covers(e.getKey())) B.put(e.getKey(), e.getValue());
        TreeSet<String> paths = new TreeSet<>();
        paths.addAll(L.keySet());
        paths.addAll(R.keySet());
        paths.addAll(B.keySet());

        List<Op> ops = new ArrayList<>();
        List<String> localGone = new ArrayList<>(), remoteGone = new ArrayList<>();
        List<String> localNew = new ArrayList<>(), remoteNew = new ArrayList<>();
        for (String p : paths) {
            Meta l = L.get(p), r = R.get(p);
            SyncState.Base b = B.get(p);
            if (b == null) {
                if (l != null && r == null) localNew.add(p);
                else if (l == null && r != null) remoteNew.add(p);
                else if (l != null) ops.add(new Op(Kind.BOTH, p, null));
                continue;
            }
            boolean lc = l != null && !l.equals(b.local);
            boolean rc = r != null && !r.equals(b.remote);
            if (l == null && r == null) ops.add(new Op(Kind.FORGET, p, null));
            else if (l == null) {
                if (rc) ops.add(new Op(Kind.DOWNLOAD, p, null));   // deleted here, changed there: the change wins, file comes back
                else localGone.add(p);
            } else if (r == null) {
                if (lc) ops.add(new Op(Kind.UPLOAD, p, null));     // changed here, deleted there: the change wins
                else remoteGone.add(p);
            } else if (lc && rc) ops.add(new Op(Kind.BOTH, p, null));
            else if (lc) ops.add(new Op(Kind.UPLOAD, p, null));
            else if (rc) ops.add(new Op(Kind.DOWNLOAD, p, null));
        }

        // a file that vanished and a new one with the same size and date appeared on the same side = a rename
        Map<String, String> renL = pairRenames(localGone, localNew, B, L, true);
        Map<String, String> renR = pairRenames(remoteGone, remoteNew, B, R, false);
        for (Map.Entry<String, String> e : renL.entrySet()) ops.add(new Op(Kind.MOVE_REMOTE, e.getKey(), e.getValue()));
        for (Map.Entry<String, String> e : renR.entrySet()) ops.add(new Op(Kind.MOVE_LOCAL, e.getKey(), e.getValue()));
        for (String p : localNew) if (!renL.containsValue(p)) ops.add(new Op(Kind.UPLOAD, p, null));
        for (String p : remoteNew) if (!renR.containsValue(p)) ops.add(new Op(Kind.DOWNLOAD, p, null));
        for (String p : localGone) if (!renL.containsKey(p)) ops.add(new Op(Kind.TRASH_REMOTE, p, null));
        for (String p : remoteGone) if (!renR.containsKey(p)) ops.add(new Op(Kind.TRASH_LOCAL, p, null));

        Collections.sort(ops, new Comparator<Op>() {
            @Override public int compare(Op a, Op b) {
                int c = a.kind.compareTo(b.kind);
                return c != 0 ? c : a.path.compareTo(b.path);
            }
        });
        return ops;
    }

    /** gone path -> new path, only when exactly one gone file and one new file have the same size+date. */
    private static Map<String, String> pairRenames(List<String> gone, List<String> fresh,
                                                   Map<String, SyncState.Base> B, Map<String, Meta> side, boolean localSide) {
        Map<Meta, List<String>> goneBy = new HashMap<>(), freshBy = new HashMap<>();
        for (String p : gone) {
            SyncState.Base b = B.get(p);
            Meta m = localSide ? b.local : b.remote;
            List<String> l = goneBy.get(m);
            if (l == null) goneBy.put(m, l = new ArrayList<>());
            l.add(p);
        }
        for (String q : fresh) {
            Meta m = side.get(q);
            List<String> l = freshBy.get(m);
            if (l == null) freshBy.put(m, l = new ArrayList<>());
            l.add(q);
        }
        Map<String, String> out = new TreeMap<>();
        for (Map.Entry<Meta, List<String>> e : goneBy.entrySet()) {
            List<String> f = freshBy.get(e.getKey());
            if (e.getValue().size() == 1 && f != null && f.size() == 1) out.put(e.getValue().get(0), f.get(0));
        }
        return out;
    }

    // ================= execute =================
    private boolean execute(List<Op> ops, Map<String, Meta> L, Map<String, Meta> R, Result res) {
        boolean again = false;
        for (Op op : ops) {
            if (ls.cancelled()) {
                res.cancelled = true;
                return false;
            }
            try {
                switch (op.kind) {
                    case MOVE_REMOTE: {
                        remote.move(op.path, op.to);
                        Meta rm = remote.stat(op.to);
                        st.base.remove(op.path);
                        if (rm != null) st.base.put(op.to, new SyncState.Base(L.get(op.to), rm));
                        res.moved++;
                        break;
                    }
                    case MOVE_LOCAL: {
                        local.move(op.path, op.to);
                        Meta lm = local.stat(op.to);
                        st.base.remove(op.path);
                        if (lm != null) st.base.put(op.to, new SyncState.Base(lm, R.get(op.to)));
                        res.moved++;
                        break;
                    }
                    case BOTH:
                        if (resolveBoth(op.path, L.get(op.path), R.get(op.path), res)) again = true;
                        break;
                    case UPLOAD:
                        upload(op.path, L.get(op.path), R.get(op.path), res);
                        break;
                    case DOWNLOAD:
                        download(op.path, L.get(op.path), R.get(op.path), res);
                        break;
                    case TRASH_REMOTE:
                        remote.trash(op.path, st.base.get(op.path).remote);
                        st.base.remove(op.path);
                        res.trashed++;
                        break;
                    case TRASH_LOCAL: {
                        Meta cur = local.stat(op.path);
                        if (cur != null && !cur.equals(st.base.get(op.path).local)) {
                            res.errors.put(op.path, "Changed on this phone while syncing; kept");
                        } else {
                            if (cur != null) local.trash(op.path);
                            st.base.remove(op.path);
                            res.trashed++;
                        }
                        break;
                    }
                    case FORGET:
                        st.base.remove(op.path);
                        break;
                    default:
                        break;
                }
            } catch (RemoteApi.Changed e) {
                res.errors.put(op.path, "Changed on the other phone meanwhile; will retry (" + msg(e) + ")");
            } catch (IOException e) {
                res.errors.put(op.path, msg(e));
                if (!remote.ping()) {
                    res.offline = true;
                    res.note = "Connection lost during sync";
                    save(true);
                    return false;
                }
            }
            save(false);
        }
        return again;
    }

    /** Both phones changed the file. Same content = fine. Different = keep both, newer one keeps the name. */
    private boolean resolveBoth(String p, Meta l, Meta r, Result res) throws IOException {
        if (l.size == r.size && local.sha256(p).equals(remote.sha256(p))) {
            st.base.put(p, new SyncState.Base(l, r));
            res.adopted++;
            return false;
        }
        boolean remoteWins = r.mtime >= l.mtime;
        String c;
        if (remoteWins) {
            int n = 0;
            do c = Util.conflictName(p, localName, n++); while (local.file(c).exists());
            local.move(p, c);
        } else {
            int n = 0;
            do c = Util.conflictName(p, remoteName, n++); while (remote.stat(c) != null);
            remote.move(p, c);
        }
        st.base.remove(p);
        res.conflicts.add(c);
        return true;   // next pass copies the winner and the conflict copy to the other phone
    }

    private void upload(String p, Meta l, Meta expectRemote, Result res) throws IOException {
        Meta cur = local.stat(p);
        if (cur == null || !cur.equals(l)) {
            res.errors.put(p, "Changed on this phone while syncing; will retry");
            return;
        }
        long staged = remote.staged(p, l.size, l.mtime);
        if (staged < 0 || staged > l.size) staged = 0;
        long off = staged;
        try (FileInputStream in = new FileInputStream(local.file(p))) {
            in.getChannel().position(off);
            while (off < l.size) {
                int n = (int) Math.min(CHUNK, l.size - off);
                final long base = off;
                final String path = p;
                remote.put(p, l.size, l.mtime, off, new Counting(in, n, new Counting.Tick() {
                    @Override public void tick(long done) {
                        ls.progress("Sending", path, base + done, l.size);
                    }
                }), n);
                off += n;
                if (ls.cancelled()) {
                    res.cancelled = true;
                    return;      // staged bytes stay on the other phone; the next run continues from there
                }
            }
        }
        String sha = l.size <= HASH_MAX ? local.sha256(p) : null;
        Meta rm = remote.commit(p, l.size, l.mtime, expectRemote, sha);
        // if the file changed while it was being sent, base keeps the OLD local state, so the next run sends the new one
        st.base.put(p, new SyncState.Base(l, rm));
        res.up++;
    }

    private void download(String p, Meta expectLocal, Meta r, Result res) throws IOException {
        File part = local.partFile(p, r);
        long have = part.exists() ? part.length() : 0;
        if (have > r.size) {
            part.delete();
            have = 0;
        }
        long done = have;
        if (done < r.size || !part.exists()) {
            try (InputStream in = remote.openRead(p, have); RandomAccessFile raf = new RandomAccessFile(part, "rw")) {
                raf.seek(have);
                byte[] buf = new byte[256 << 10];
                while (done < r.size) {
                    int n = in.read(buf);
                    if (n < 0) break;
                    raf.write(buf, 0, n);
                    done += n;
                    ls.progress("Receiving", p, done, r.size);
                    if (ls.cancelled()) {
                        res.cancelled = true;
                        return;     // the part file stays; the next run continues from there
                    }
                }
            }
        }
        if (done < r.size) throw new IOException("Connection dropped (" + done + " of " + r.size + " bytes)");
        Meta now = remote.stat(p);
        if (now == null || !now.equals(r)) {
            part.delete();
            res.errors.put(p, "Changed on the other phone while copying; will retry");
            return;
        }
        Meta cur = local.stat(p);
        boolean same = cur == null ? expectLocal == null : cur.equals(expectLocal);
        if (!same) {
            res.errors.put(p, "Changed on this phone while copying; will retry");
            return;
        }
        local.replaceWith(part, p, r.mtime);
        st.base.put(p, new SyncState.Base(local.stat(p), r));
        res.down++;
    }

    // ================= pending changes (works with no connection at all) =================
    public static List<Pending> pending(LocalFs local, SyncState st) {
        List<Pending> out = new ArrayList<>();
        for (Sel sel : st.sels) {
            Map<String, Meta> L;
            try {
                if (sel.dir && !local.file(sel.rel).isDirectory() && st.hasBaseUnder(sel))
                    throw new IOException("Local folder is missing");
                L = local.scan(sel);
            } catch (IOException e) {
                out.add(new Pending("error", sel.rel + ": " + msg(e)));
                continue;
            }
            List<String> gone = new ArrayList<>(), fresh = new ArrayList<>();
            Map<String, SyncState.Base> B = new TreeMap<>();
            for (Map.Entry<String, SyncState.Base> e : st.base.entrySet()) if (sel.covers(e.getKey())) B.put(e.getKey(), e.getValue());
            for (String p : L.keySet()) {
                SyncState.Base b = B.get(p);
                if (b == null) fresh.add(p);
                else if (!L.get(p).equals(b.local)) out.add(new Pending("modified", p));
            }
            for (String p : B.keySet()) if (!L.containsKey(p)) gone.add(p);
            Map<String, String> ren = pairRenames(gone, fresh, B, L, true);
            for (Map.Entry<String, String> e : ren.entrySet()) out.add(new Pending("renamed", e.getKey() + " -> " + e.getValue()));
            for (String p : fresh) if (!ren.containsValue(p)) out.add(new Pending("new", p));
            for (String p : gone) if (!ren.containsKey(p)) out.add(new Pending("deleted", p));
        }
        return out;
    }

    private static String msg(Exception e) {
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    /** Limits an input stream to n bytes and reports progress. */
    private static final class Counting extends InputStream {
        interface Tick {
            void tick(long done);
        }

        private final InputStream in;
        private final long limit;
        private final Tick tick;
        private long read;

        Counting(InputStream in, long limit, Tick tick) {
            this.in = in;
            this.limit = limit;
            this.tick = tick;
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (read >= limit) return -1;
            int n = in.read(b, off, (int) Math.min(len, limit - read));
            if (n > 0) {
                read += n;
                tick.tick(read);
            }
            return n;
        }

        @Override public void close() {
            // the underlying file stream is closed by its owner
        }
    }
}
