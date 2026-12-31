package com.phonelink.app.sync;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.util.Map;
import java.util.TreeMap;

/** RemoteApi over the other phone's HTTP server (/sync/...). The token is the login token of a paired phone. */
public final class HttpRemote implements RemoteApi {
    /** Lets the app open connections on the right network (Wi-Fi / hotspot) instead of the default one. */
    public interface Opener {
        URLConnection open(URL url) throws IOException;
    }

    private final String host;
    private final int port;
    private final String token;
    private final Opener opener;

    public HttpRemote(String host, int port, String token, Opener opener) {
        this.host = host;
        this.port = port;
        this.token = token;
        this.opener = opener;
    }

    private HttpURLConnection open(String endpoint, boolean sync, String... kv) throws IOException {
        StringBuilder u = new StringBuilder("http://").append(host.indexOf(':') >= 0 ? "[" + host + "]" : host)
                .append(':').append(port).append('/').append(sync ? "sync/" : "").append(endpoint).append("?t=").append(Util.enc(token));
        for (int i = 0; i + 1 < kv.length; i += 2) u.append('&').append(kv[i]).append('=').append(Util.enc(kv[i + 1]));
        HttpURLConnection c = (HttpURLConnection) opener.open(new URL(u.toString()));
        c.setConnectTimeout(4000);
        c.setReadTimeout(20000);
        c.setUseCaches(false);
        c.setRequestProperty("Accept-Encoding", "identity");
        return c;
    }

    private static String bodyOf(HttpURLConnection c) {
        try {
            InputStream in = c.getErrorStream();
            if (in == null) return "HTTP " + c.getResponseCode();
            try (InputStream i = in) {
                java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
                byte[] b = new byte[4096];
                int n;
                while ((n = i.read(b)) > 0 && o.size() < 8192) o.write(b, 0, n);
                String s = new String(o.toByteArray(), "UTF-8").trim();
                return s.isEmpty() ? "HTTP " + c.getResponseCode() : s;
            }
        } catch (IOException e) {
            return "HTTP error";
        }
    }

    private static void check(HttpURLConnection c) throws IOException {
        int code = c.getResponseCode();
        if (code / 100 == 2) return;
        String m = bodyOf(c);
        c.disconnect();
        if (code == 403) throw new Denied(m);
        if (code == 404) throw new NotFound(m);
        if (code == 409) throw new Changed(m);
        throw new IOException(m);
    }

    private String text(String endpoint, String... kv) throws IOException {
        HttpURLConnection c = open(endpoint, true, kv);
        try {
            check(c);
            try (InputStream in = c.getInputStream()) {
                java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
                byte[] b = new byte[1 << 16];
                int n;
                while ((n = in.read(b)) > 0) o.write(b, 0, n);
                return new String(o.toByteArray(), "UTF-8");
            }
        } finally {
            c.disconnect();
        }
    }

    @Override public boolean ping() {
        try {
            HttpURLConnection c = open("ping", false);
            c.setConnectTimeout(2000);
            c.setReadTimeout(3000);
            try {
                return c.getResponseCode() == 200;
            } finally {
                c.disconnect();
            }
        } catch (IOException e) {
            return false;
        }
    }

    @Override public Map<String, Meta> tree(String rel) throws IOException {
        String t = text("tree", "path", rel);
        Map<String, Meta> out = new TreeMap<>();
        for (String line : t.split("\n")) {
            if (line.isEmpty()) continue;
            String[] p = line.split("\t", 3);
            if (p.length < 3) throw new IOException("Bad answer from the other phone");
            out.put(Util.dec(p[2]), new Meta(Long.parseLong(p[0]), Long.parseLong(p[1])));
        }
        return out;
    }

    @Override public Meta stat(String rel) throws IOException {
        String t = text("stat", "path", rel).trim();
        if (t.equals("-")) return null;
        if (t.equals("d")) throw new IOException("Is a folder: " + rel);
        String[] p = t.split("\t");
        return new Meta(Long.parseLong(p[1]), Long.parseLong(p[2]));
    }

    @Override public String sha256(String rel) throws IOException {
        return text("hash", "path", rel).trim();
    }

    @Override public InputStream openRead(String rel, long offset) throws IOException {
        HttpURLConnection c = open("read", true, "path", rel, "offset", String.valueOf(offset));
        c.setReadTimeout(30000);
        check(c);
        return c.getInputStream();
    }

    @Override public long staged(String rel, long size, long mtime) throws IOException {
        return Long.parseLong(text("staged", "path", rel, "size", String.valueOf(size), "mtime", String.valueOf(mtime)).trim());
    }

    @Override public void put(String rel, long size, long mtime, long offset, InputStream in, long len) throws IOException {
        HttpURLConnection c = open("put", true, "path", rel, "size", String.valueOf(size), "mtime", String.valueOf(mtime),
                "offset", String.valueOf(offset));
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setReadTimeout(120000);
        c.setRequestProperty("Content-Type", "application/octet-stream");
        c.setFixedLengthStreamingMode(len);
        try {
            try (OutputStream o = c.getOutputStream()) {
                byte[] buf = new byte[1 << 18];
                long left = len;
                while (left > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) throw new IOException("Cannot read the file");
                    o.write(buf, 0, n);
                    left -= n;
                }
            }
            check(c);
        } finally {
            c.disconnect();
        }
    }

    @Override public Meta commit(String rel, long size, long mtime, Meta expect, String sha) throws IOException {
        String t = text("commit", "path", rel, "size", String.valueOf(size), "mtime", String.valueOf(mtime),
                "expect", expect == null ? "none" : expect.size + ":" + expect.mtime, "sha", sha == null ? "" : sha);
        String[] p = t.trim().split("\t");
        return new Meta(Long.parseLong(p[1]), Long.parseLong(p[2]));
    }

    @Override public void move(String from, String to) throws IOException {
        text("move", "from", from, "to", to);
    }

    @Override public void trash(String rel, Meta expect) throws IOException {
        text("trash", "path", rel, "expect", expect == null ? "none" : expect.size + ":" + expect.mtime);
    }
}
