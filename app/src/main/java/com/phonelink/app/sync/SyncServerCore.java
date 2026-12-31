package com.phonelink.app.sync;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;

/**
 * The sharing side of sync: handles /sync/<endpoint> requests. Pure Java so it can be tested on a PC;
 * the app's HTTP server only translates requests into calls to handle().
 * Writes go to a staging file first and are moved into place only on commit; replaced and deleted files go to
 * <storage root>/.phonelink-trash/<time>/ and are purged after 30 days.
 */
public final class SyncServerCore {
    public interface Roots {
        /** Storage root for a volume name such as "Internal storage"; null if there is no such storage right now. */
        File root(String volume);
    }

    public static final class Reply {
        public final int status;
        public final String type;
        public final byte[] bytes;       // small bodies
        public final InputStream stream; // file bodies
        public final long length;

        Reply(int status, String type, byte[] bytes, InputStream stream, long length) {
            this.status = status;
            this.type = type;
            this.bytes = bytes;
            this.stream = stream;
            this.length = length;
        }
    }

    private static final class Failure extends RuntimeException {
        final int status;

        Failure(int status, String m) {
            super(m);
            this.status = status;
        }
    }

    private static final long TRASH_DAYS = 30;
    private final Roots roots;
    private volatile long lastPurge;

    public SyncServerCore(Roots roots) {
        this.roots = roots;
    }

    public Reply handle(String ep, Map<String, String> q, InputStream body, long bodyLen) {
        try {
            switch (ep) {
                case "tree": return tree(q.get("path"));
                case "stat": return stat(q.get("path"));
                case "hash": return hash(q.get("path"));
                case "read": return read(q.get("path"), num(q, "offset", 0));
                case "staged": return staged(q.get("path"), num(q, "size", -1), num(q, "mtime", -1));
                case "put": return put(q.get("path"), num(q, "size", -1), num(q, "mtime", -1), num(q, "offset", -1), body, bodyLen);
                case "commit": return commit(q.get("path"), num(q, "size", -1), num(q, "mtime", -1), q.get("expect"), q.get("sha"));
                case "move": return move(q.get("from"), q.get("to"));
                case "trash": return trash(q.get("path"), q.get("expect"));
                default: return text(404, "unknown sync request");
            }
        } catch (Failure f) {
            return text(f.status, f.getMessage());
        } catch (SecurityException e) {
            return text(403, String.valueOf(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return text(400, String.valueOf(e.getMessage()));
        } catch (IOException e) {
            return text(500, String.valueOf(e.getMessage()));
        } catch (RuntimeException e) {
            return text(500, String.valueOf(e));
        }
    }

    // ---------- helpers ----------
    private static Reply text(int status, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        return new Reply(status, "text/plain; charset=utf-8", b, null, b.length);
    }

    private static long num(Map<String, String> q, String k, long def) {
        String v = q.get(k);
        if (v == null || v.isEmpty()) return def;
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("bad number: " + k);
        }
    }

    private static final class Target {
        final File root;
        final File file;
        final String rest;   // path inside the volume
        final String rel;    // full path including the volume name

        Target(File root, File file, String rest, String rel) {
            this.root = root;
            this.file = file;
            this.rest = rest;
            this.rel = rel;
        }
    }

    private Target resolve(String relIn) throws IOException {
        if (relIn == null) throw new IllegalArgumentException("path missing");
        String rel;
        try {
            rel = Util.cleanRel(relIn);
        } catch (IllegalArgumentException e) {
            throw new SecurityException("bad path");
        }
        String vol = rel.indexOf('/') >= 0 ? rel.substring(0, rel.indexOf('/')) : rel;
        String rest = rel.indexOf('/') >= 0 ? rel.substring(rel.indexOf('/') + 1) : "";
        File root = roots.root(vol);
        if (root == null) throw new Failure(503, "Storage not available: " + vol);   // never "not found": an unplugged SD card is not a deletion
        File canonRoot = root.getCanonicalFile();
        File f = new File(canonRoot, rest).getCanonicalFile();
        if (!f.getPath().equals(canonRoot.getPath()) && !f.getPath().startsWith(canonRoot.getPath() + File.separator))
            throw new SecurityException("Outside storage");
        if (rest.startsWith(".phonelink-") || rest.contains("/.phonelink-")) throw new SecurityException("Reserved folder");
        return new Target(canonRoot, f, rest, rel);
    }

    private Target mutable(String rel) throws IOException {
        Target t = resolve(rel);
        if (t.rest.isEmpty()) throw new SecurityException("Cannot change a storage root");
        return t;
    }

    private static String metaText(File f) {
        return f.length() + ":" + f.lastModified();
    }

    private static void checkExpect(File f, String expect) {
        if (expect == null || expect.equals("none")) {
            if (f.exists()) throw new Failure(409, "Already exists on this phone");
            return;
        }
        if (!f.isFile()) throw new Failure(409, "No longer exists on this phone");
        if (!metaText(f).equals(expect)) throw new Failure(409, "Changed on this phone");
    }

    private static File staging(File target, long size, long mtime) {
        return new File(target.getParentFile(), target.getName() + "." + size + "-" + mtime + ".phonelink-part");
    }

    // ---------- reading ----------
    private Reply tree(String path) throws IOException {
        Target t = resolve(path);
        if (!t.file.exists()) return text(404, "not found");
        StringBuilder sb = new StringBuilder();
        if (t.file.isFile()) line(sb, t.file, t.rel);
        else walk(t.file, t.rel, sb);
        return text(200, sb.toString());
    }

    private void walk(File dir, String rel, StringBuilder sb) throws IOException {
        File[] kids = dir.listFiles();
        if (kids == null) throw new IOException("Cannot read folder");
        for (File k : kids) {
            String n = k.getName();
            if (LocalFs.skip(n) || Files.isSymbolicLink(k.toPath())) continue;
            String r = rel + "/" + n;
            if (k.isDirectory()) walk(k, r, sb);
            else if (k.isFile()) line(sb, k, r);
        }
    }

    private static void line(StringBuilder sb, File f, String rel) {
        sb.append(f.length()).append('\t').append(f.lastModified()).append('\t').append(Util.enc(rel)).append('\n');
    }

    private Reply stat(String path) throws IOException {
        File f = resolve(path).file;
        if (f.isFile()) return text(200, "f\t" + f.length() + "\t" + f.lastModified());
        return text(200, f.isDirectory() ? "d" : "-");
    }

    private Reply hash(String path) throws IOException {
        File f = resolve(path).file;
        if (!f.isFile()) throw new Failure(404, "not found");
        return text(200, Util.sha256(f));
    }

    private Reply read(String path, long offset) throws IOException {
        File f = resolve(path).file;
        if (!f.isFile()) throw new Failure(404, "not found");
        long size = f.length();
        if (offset < 0 || offset > size) throw new Failure(416, "bad offset");
        FileInputStream in = new FileInputStream(f);
        try {
            in.getChannel().position(offset);
        } catch (IOException e) {
            in.close();
            throw e;
        }
        return new Reply(200, "application/octet-stream", null, in, size - offset);
    }

    // ---------- writing ----------
    private Reply staged(String path, long size, long mtime) throws IOException {
        Target t = mutable(path);
        File st = staging(t.file, size, mtime);
        return text(200, String.valueOf(st.isFile() ? st.length() : 0L));
    }

    private Reply put(String path, long size, long mtime, long off, InputStream body, long len) throws IOException {
        Target t = mutable(path);
        if (size < 0 || mtime < 0 || off < 0 || len < 0 || off + len > size) throw new IllegalArgumentException("bad range");
        File parent = t.file.getParentFile();
        if (!parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) throw new Failure(409, "Cannot create folder");
        File st = staging(t.file, size, mtime);
        if (off == 0) {
            File[] sib = parent.listFiles();
            if (sib != null) {
                for (File s : sib) {
                    String n = s.getName();
                    if (n.startsWith(t.file.getName() + ".") && n.endsWith(".phonelink-part") && !n.equals(st.getName())) s.delete();
                }
            }
        }
        long have = st.isFile() ? st.length() : 0;
        if (off > have) throw new Failure(409, "gap: have " + have);
        long left = len;
        try (RandomAccessFile raf = new RandomAccessFile(st, "rw")) {
            raf.seek(off);
            byte[] buf = new byte[1 << 18];
            while (left > 0) {
                int n = body.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                raf.write(buf, 0, n);
                left -= n;
            }
        }
        if (left > 0) throw new Failure(400, "incomplete");   // what arrived stays: the sender resumes from there
        return text(200, "OK " + st.length());
    }

    private Reply commit(String path, long size, long mtime, String expect, String sha) throws IOException {
        Target t = mutable(path);
        File st = staging(t.file, size, mtime);
        if (!st.isFile()) {
            if (size != 0) throw new Failure(409, "nothing staged");
            File parent = t.file.getParentFile();
            if (!parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) throw new Failure(409, "Cannot create folder");
            st.createNewFile();
        }
        if (st.length() != size) throw new Failure(409, "incomplete: have " + st.length());
        if (sha != null && !sha.isEmpty() && !sha.equalsIgnoreCase(Util.sha256(st))) {
            st.delete();
            throw new Failure(400, "checksum mismatch, send again");
        }
        checkExpect(t.file, expect);
        if (t.file.exists()) trashFile(t, t.file);
        Util.moveNoOverwrite(st, t.file);
        t.file.setLastModified(mtime);
        return text(200, "OK\t" + t.file.length() + "\t" + t.file.lastModified());
    }

    private Reply move(String from, String to) throws IOException {
        Target a = mutable(from), b = mutable(to);
        if (!a.root.equals(b.root)) throw new IllegalArgumentException("different storage");
        if (!a.file.isFile()) throw new Failure(404, "not found");
        if (b.file.exists()) throw new Failure(409, "Already exists on this phone");
        Util.moveNoOverwrite(a.file, b.file);
        return text(200, "OK");
    }

    private Reply trash(String path, String expect) throws IOException {
        Target t = mutable(path);
        if (!t.file.isFile()) throw new Failure(404, "not found");
        if (expect != null && !expect.equals("none") && !metaText(t.file).equals(expect)) throw new Failure(409, "Changed on this phone");
        trashFile(t, t.file);
        purgeTrash(t.root);
        return text(200, "OK");
    }

    private void trashFile(Target t, File f) throws IOException {
        File tr = new File(t.root, LocalFs.TRASH);
        tr.mkdirs();
        try {
            new File(tr, ".nomedia").createNewFile();
        } catch (IOException ignored) {
        }
        File dest = new File(new File(tr, Util.stamp()), t.rest);
        int i = 0;
        while (dest.exists()) dest = new File(new File(tr, Util.stamp() + "-" + (++i)), t.rest);
        Util.moveNoOverwrite(f, dest);
    }

    private void purgeTrash(File root) {
        long now = System.currentTimeMillis();
        if (now - lastPurge < 3600000L) return;
        lastPurge = now;
        File[] stamps = new File(root, LocalFs.TRASH).listFiles();
        if (stamps == null) return;
        for (File s : stamps) if (s.isDirectory() && s.lastModified() < now - TRASH_DAYS * 86400000L) LocalFs.deleteTree(s);
    }
}
