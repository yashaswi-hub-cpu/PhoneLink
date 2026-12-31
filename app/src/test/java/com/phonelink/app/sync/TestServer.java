package com.phonelink.app.sync;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/** Stands in for the phone's HTTP server: same URLs and token rule, real sockets, backed by the real SyncServerCore. */
final class TestServer {
    final HttpServer http;
    final String token = "secret-token";
    final SyncServerCore core;
    volatile boolean down;   // simulates the other phone being unreachable

    TestServer(final File volumeRoot) throws IOException {
        core = new SyncServerCore(new SyncServerCore.Roots() {
            @Override public File root(String v) {
                return v.equals("Internal storage") ? volumeRoot : null;
            }
        });
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.setExecutor(Executors.newFixedThreadPool(4));
        http.createContext("/", new com.sun.net.httpserver.HttpHandler() {
            @Override public void handle(HttpExchange ex) throws IOException {
                serve(ex);
            }
        });
        http.start();
    }

    int port() {
        return http.getAddress().getPort();
    }

    void stop() {
        http.stop(0);
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> m = new HashMap<>();
        if (raw == null) return m;
        for (String kv : raw.split("&")) {
            int i = kv.indexOf('=');
            try {
                if (i < 0) m.put(URLDecoder.decode(kv, "UTF-8"), "");
                else m.put(URLDecoder.decode(kv.substring(0, i), "UTF-8"), URLDecoder.decode(kv.substring(i + 1), "UTF-8"));
            } catch (IOException ignored) {
            }
        }
        return m;
    }

    private void send(HttpExchange ex, int status, byte[] b) throws IOException {
        if (b.length == 0) {
            ex.sendResponseHeaders(status, -1);
            return;
        }
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream o = ex.getResponseBody()) {
            o.write(b);
        }
    }

    private void serve(HttpExchange ex) throws IOException {
        try {
            if (down) {
                ex.close();
                return;
            }
            Map<String, String> q = query(ex.getRequestURI().getRawQuery());
            if (!token.equals(q.get("t"))) {
                send(ex, 403, "Wrong PIN".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String path = ex.getRequestURI().getPath();
            if (path.equals("/ping")) {
                send(ex, 200, "ok".getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (!path.startsWith("/sync/")) {
                send(ex, 404, "Not found".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String cl = ex.getRequestHeaders().getFirst("Content-Length");
            long len = cl == null ? 0 : Long.parseLong(cl);
            SyncServerCore.Reply r = core.handle(path.substring(6), q, ex.getRequestBody(), len);
            ex.getResponseHeaders().set("Content-Type", r.type);
            if (r.stream != null) {
                try (InputStream in = r.stream) {
                    if (r.length == 0) {
                        ex.sendResponseHeaders(r.status, -1);
                    } else {
                        ex.sendResponseHeaders(r.status, r.length);
                        try (OutputStream o = ex.getResponseBody()) {
                            byte[] buf = new byte[1 << 16];
                            int n;
                            while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
                        }
                    }
                }
            } else {
                send(ex, r.status, r.bytes);
            }
        } finally {
            ex.close();
        }
    }
}
