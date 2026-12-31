package com.phonelink.app.sync;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Map;
import java.util.TreeMap;

/** This phone's copy of the synced files: <base>/<same path as on the other phone>. */
public final class LocalFs {
    public static final String TRASH = ".phonelink-trash";
    public static final String PART = ".phonelink-part";
    private static final long TRASH_DAYS = 30;

    private final File base;

    public LocalFs(File base) {
        this.base = base;
    }

    public File base() {
        return base;
    }

    public File file(String rel) {
        return new File(base, Util.cleanRel(rel));
    }

    static boolean skip(String name) {
        return name.startsWith(".phonelink-") || name.endsWith(".phonelink-part");
    }

    public Meta stat(String rel) {
        File f = file(rel);
        return f.isFile() ? new Meta(f.length(), f.lastModified()) : null;
    }

    /** Files of one selection. A missing folder gives an empty map: the caller decides whether that is an error. */
    public Map<String, Meta> scan(Sel s) throws IOException {
        Map<String, Meta> out = new TreeMap<>();
        if (!s.dir) {
            Meta m = stat(s.rel);
            if (m != null) out.put(s.rel, m);
            return out;
        }
        File d = file(s.rel);
        if (!d.exists()) return out;
        if (!d.isDirectory()) throw new IOException("Not a folder: " + s.rel);
        walk(d, s.rel, out);
        return out;
    }

    private void walk(File dir, String rel, Map<String, Meta> out) throws IOException {
        File[] kids = dir.listFiles();
        if (kids == null) throw new IOException("Cannot read folder: " + rel);   // never treated as empty
        for (File k : kids) {
            String n = k.getName();
            if (skip(n) || Files.isSymbolicLink(k.toPath())) continue;
            String r = rel + "/" + n;
            if (k.isDirectory()) walk(k, r, out);
            else if (k.isFile()) out.put(r, new Meta(k.length(), k.lastModified()));
        }
    }

    public String sha256(String rel) throws IOException {
        return Util.sha256(file(rel));
    }

    /** Partial download for exactly this remote version (a changed remote file gets a new part file). */
    public File partFile(String rel, Meta remote) {
        File d = new File(base, PART);
        d.mkdirs();
        nomedia(d);
        return new File(d, Util.sha1(rel + "|" + remote.size + "|" + remote.mtime) + ".part");
    }

    private static void nomedia(File dir) {
        try {
            new File(dir, ".nomedia").createNewFile();
        } catch (IOException ignored) {
        }
    }

    /** Moves the file into <base>/.phonelink-trash/<time>/<path>. Nothing is ever deleted outright. */
    public File trash(String rel) throws IOException {
        File src = file(rel);
        File root = new File(base, TRASH);
        root.mkdirs();
        nomedia(root);
        File dest = new File(new File(root, Util.stamp()), Util.cleanRel(rel));
        int i = 0;
        while (dest.exists()) dest = new File(new File(root, Util.stamp() + "-" + (++i)), Util.cleanRel(rel));
        Util.moveNoOverwrite(src, dest);
        return dest;
    }

    public void move(String from, String to) throws IOException {
        Util.moveNoOverwrite(file(from), file(to));
    }

    /** Puts a finished download in place; a file that was there goes to the trash first. */
    public void replaceWith(File part, String rel, long mtime) throws IOException {
        File dst = file(rel);
        if (dst.exists()) trash(rel);
        Util.moveNoOverwrite(part, dst);
        dst.setLastModified(mtime);
    }

    /** Deletes trash older than 30 days. */
    public void purgeTrash() {
        File root = new File(base, TRASH);
        File[] stamps = root.listFiles();
        if (stamps == null) return;
        long limit = System.currentTimeMillis() - TRASH_DAYS * 86400000L;
        for (File s : stamps) {
            if (s.isDirectory() && s.lastModified() < limit) deleteTree(s);
        }
    }

    static void deleteTree(File f) {
        File[] k = f.listFiles();
        if (k != null) for (File c : k) deleteTree(c);
        f.delete();
    }
}
