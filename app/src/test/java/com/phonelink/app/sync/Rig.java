package com.phonelink.app.sync;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Two "phones" in temp folders: the host (served by TestServer) and this phone's local copy. */
final class Rig {
    static final String VOL = "Internal storage";
    static final long T0 = 1_700_000_000_000L;

    final File tmp;
    final File host;        // the other phone's storage root (volume "Internal storage")
    final File localBase;   // this phone's copy: <localBase>/Internal storage/...
    final File stateFile;
    final TestServer srv;
    final Flaky remote;
    int cancelAfterCalls = -1;

    Rig() throws IOException {
        tmp = Files.createTempDirectory("phonelink-test").toFile();
        host = new File(tmp, "hostphone");
        localBase = new File(tmp, "mine");
        stateFile = new File(tmp, "state.tsv");
        host.mkdirs();
        localBase.mkdirs();
        srv = new TestServer(host);
        remote = new Flaky(new HttpRemote("127.0.0.1", srv.port(), srv.token, new HttpRemote.Opener() {
            @Override public java.net.URLConnection open(java.net.URL u) throws IOException {
                return u.openConnection();
            }
        }));
    }

    void close() {
        srv.stop();
        LocalFs.deleteTree(tmp);
    }

    // ----- files -----
    static void write(File f, String content, long mtime) throws IOException {
        f.getParentFile().mkdirs();
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(content.getBytes("UTF-8"));
        }
        f.setLastModified(mtime);
    }

    static void writeBytes(File f, byte[] b, long mtime) throws IOException {
        f.getParentFile().mkdirs();
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(b);
        }
        f.setLastModified(mtime);
    }

    static String read(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), "UTF-8");
    }

    File h(String rel) {
        return new File(host, rel);
    }

    File l(String rel) {
        return new File(new File(localBase, VOL), rel);
    }

    static String rp(String rel) {
        return VOL + "/" + rel;
    }

    // ----- state + engine -----
    SyncState state() {
        SyncState st = SyncState.load(stateFile);
        st.localBase = localBase.getPath();
        return st;
    }

    void select(String rel, boolean dir) throws IOException {
        SyncState st = state();
        st.addSelection(new Sel(rp(rel), dir));
        st.save(stateFile);
    }

    SyncEngine.Result sync() {
        return sync(false);
    }

    SyncEngine.Result sync(boolean approve) {
        SyncState st = state();   // reloaded from disk every time: proves the queue survives an app restart
        SyncEngine e = new SyncEngine(new LocalFs(localBase), remote, st, stateFile, "OldPhone", "A07", new SyncEngine.Listener() {
            @Override public void progress(String verb, String path, long done, long total) {
            }

            @Override public boolean cancelled() {
                return false;
            }
        });
        return e.run(approve);
    }

    List<SyncEngine.Pending> pending() {
        return SyncEngine.pending(new LocalFs(localBase), state());
    }

    /** Files in the other phone's trash (any date folder). */
    List<String> hostTrash() {
        List<String> out = new ArrayList<>();
        collect(new File(host, LocalFs.TRASH), "", out);
        return out;
    }

    List<String> localTrash() {
        List<String> out = new ArrayList<>();
        collect(new File(localBase, LocalFs.TRASH), "", out);
        return out;
    }

    private static void collect(File dir, String rel, List<String> out) {
        File[] k = dir.listFiles();
        if (k == null) return;
        for (File f : k) {
            if (f.getName().equals(".nomedia")) continue;
            String r = rel.isEmpty() ? f.getName() : rel + "/" + f.getName();
            if (f.isDirectory()) collect(f, r, out);
            else out.add(r.substring(r.indexOf('/') + 1));   // drop the date folder
        }
    }

    // ----- failure injection around the real HTTP client -----
    static final class Flaky implements RemoteApi {
        final RemoteApi d;
        int puts, reads;
        long lastReadOffset = -1, lastPutOffset = -1;
        long cutRead = -1, cutPut = -1;

        Flaky(RemoteApi d) {
            this.d = d;
        }

        @Override public boolean ping() { return d.ping(); }
        @Override public Map<String, Meta> tree(String rel) throws IOException { return d.tree(rel); }
        @Override public Meta stat(String rel) throws IOException { return d.stat(rel); }
        @Override public String sha256(String rel) throws IOException { return d.sha256(rel); }

        @Override public InputStream openRead(String rel, long offset) throws IOException {
            reads++;
            lastReadOffset = offset;
            final InputStream in = d.openRead(rel, offset);
            if (cutRead < 0) return in;
            final long cut = cutRead;
            cutRead = -1;
            return new InputStream() {
                long n;

                @Override public int read() throws IOException {
                    byte[] one = new byte[1];
                    int r = read(one, 0, 1);
                    return r < 0 ? -1 : one[0] & 0xff;
                }

                @Override public int read(byte[] b, int off, int len) throws IOException {
                    if (n >= cut) throw new IOException("connection cut (test)");
                    int r = in.read(b, off, (int) Math.min(len, cut - n));
                    if (r > 0) n += r;
                    return r;
                }

                @Override public void close() throws IOException { in.close(); }
            };
        }

        @Override public long staged(String rel, long size, long mtime) throws IOException { return d.staged(rel, size, mtime); }

        @Override public void put(String rel, long size, long mtime, long offset, InputStream in, long len) throws IOException {
            puts++;
            lastPutOffset = offset;
            if (cutPut >= 0) {
                long c = Math.min(cutPut, len);
                cutPut = -1;
                d.put(rel, size, mtime, offset, in, c);          // the first c bytes arrive ...
                throw new IOException("connection cut (test)");   // ... then the link drops
            }
            d.put(rel, size, mtime, offset, in, len);
        }

        @Override public Meta commit(String rel, long size, long mtime, Meta expect, String sha) throws IOException {
            return d.commit(rel, size, mtime, expect, sha);
        }

        @Override public void move(String from, String to) throws IOException { d.move(from, to); }
        @Override public void trash(String rel, Meta expect) throws IOException { d.trash(rel, expect); }
    }
}
