package com.yingjian.ar;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Standalone local integration tests. No external network or TLS overrides. */
public final class DavTest {
    private static final String AUTH = "Basic " + Base64.getEncoder().encodeToString("alice:secret".getBytes(StandardCharsets.UTF_8));
    private static final String AUTH2 = "Basic " + Base64.getEncoder().encodeToString("bob:secret".getBytes(StandardCharsets.UTF_8));
    private final Map<String,byte[]> files = new HashMap<>();
    private final Set<String> dirs = new HashSet<>(Arrays.asList("/dav/", "/dav/existing/"));
    private final AtomicInteger ranges = new AtomicInteger(), gets = new AtomicInteger(), deletes = new AtomicInteger();
    private final HttpServer server;
    private String etag = "\"v1\"";
    private boolean noRange, badRange, readOnly;
    private String redirect;
    private int unexpectedAuth;
    private byte[] data = new byte[700000];

    DavTest() throws Exception {
        for (int i = 0; i < data.length; i++) data[i] = (byte)(i * 31 + i / 257);
        files.put("/dav/movie.bin", data);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::serve);
        server.start();
    }

    private static void reply(HttpExchange x, int code, byte[] body) throws IOException {
        x.sendResponseHeaders(code, body == null ? -1 : body.length);
        if (body != null) try (OutputStream out = x.getResponseBody()) { out.write(body); }
        x.close();
    }
    private static byte[] read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = new byte[4096];
        for (int n; (n = in.read(b)) != -1;) out.write(b, 0, n);
        return out.toByteArray();
    }
    private void serve(HttpExchange x) throws IOException {
        String path = x.getRequestURI().getPath(), method = x.getRequestMethod();
        String auth = x.getRequestHeaders().getFirst("Authorization");
        if (!AUTH.equals(auth) && !AUTH2.equals(auth)) {
            unexpectedAuth++; reply(x, 401, null); return;
        }
        if (redirect != null && (method.equals("GET") || method.equals("HEAD"))) {
            x.getResponseHeaders().set("Location", redirect); reply(x, 302, null); return;
        }
        if (method.equals("PROPFIND")) {
            boolean dir = dirs.contains(path);
            byte[] file = files.get(path);
            if (!dir && file == null) { reply(x, 404, null); return; }
            String xml = "<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>/dav/</d:href>" +
                "<d:propstat><d:prop><d:resourcetype>" + (dir ? "<d:collection/>" : "") +
                "</d:resourcetype><d:getcontentlength>" + (dir ? 0 : file.length) +
                "</d:getcontentlength><d:getetag>" + etag.replace("\"", "&quot;") +
                "</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>";
            reply(x, 207, xml.getBytes(StandardCharsets.UTF_8)); return;
        }
        if (method.equals("MKCOL")) {
            if (dirs.contains(path)) reply(x, 405, null);
            else { dirs.add(path); reply(x, 201, null); }
            return;
        }
        if (method.equals("PUT")) {
            if (readOnly) { reply(x, 403, null); return; }
            if ("*".equals(x.getRequestHeaders().getFirst("If-None-Match")) && files.containsKey(path)) {
                reply(x, 412, null); return;
            }
            files.put(path, read(x.getRequestBody())); reply(x, 201, null); return;
        }
        if (method.equals("DELETE")) {
            deletes.incrementAndGet();
            if (!path.startsWith("/dav/.yingjian-probe-")) throw new AssertionError("unsafe delete");
            files.remove(path); reply(x, 204, null); return;
        }
        byte[] body = files.get(path);
        if (body == null) { reply(x, 404, null); return; }
        if (method.equals("HEAD")) {
            x.getResponseHeaders().set("Content-Length", String.valueOf(body.length));
            x.getResponseHeaders().set("ETag", etag);
            reply(x, 200, null); return;
        }
        if (method.equals("GET")) {
            gets.incrementAndGet();
            x.getResponseHeaders().set("ETag", etag);
            String ifMatch = x.getRequestHeaders().getFirst("If-Match");
            if (ifMatch != null && !ifMatch.equals(etag)) { reply(x, 412, null); return; }
            String range = x.getRequestHeaders().getFirst("Range");
            if (range != null && !noRange) {
                ranges.incrementAndGet();
                String[] parts = range.substring(6).split("-");
                int start = Integer.parseInt(parts[0]), end = Integer.parseInt(parts[1]);
                if (start < 0 || end >= body.length || end < start) { reply(x, 416, null); return; }
                x.getResponseHeaders().set("Content-Range", "bytes " + (badRange ? start+1 : start) + "-" + end + "/" + body.length);
                reply(x, 206, Arrays.copyOfRange(body, start, end+1)); return;
            }
            reply(x, 200, body); return;
        }
        reply(x, 405, null);
    }

    private String url() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/dav/"; }
    private Dav dav() { return new Dav(url(), "alice", "secret", true); }
    private static void require(boolean b, String message) { if (!b) throw new AssertionError(message); }
    private interface IOAction { void run() throws Exception; }
    private static void fails(IOAction action, String message) throws Exception {
        try { action.run(); } catch (IOException | IllegalArgumentException expected) {
            require(!String.valueOf(expected.getMessage()).contains("secret"), "secret leaked");
            return;
        }
        throw new AssertionError("expected failure: " + message);
    }
    private static long cacheSize(File dir) {
        File[] files = new File(dir, "yingjian-dav-v1").listFiles();
        long n = 0;
        if (files != null) for (File f : files) if (f.getName().endsWith(".dav")) n += f.length();
        return n;
    }
    private void run(File dir) throws Exception {
        fails(() -> new Dav(url(), "alice", "secret"), "HTTP not allowed in production");
        fails(() -> new Dav("https://alice:secret@example.com/dav/", "alice", "secret"), "URL credentials");
        try (Dav d = dav()) {
            require(d.check().contains("分段"), "probe checks range");
            require(deletes.get() == 1 && files.size() == 1, "probe removed");
            d.mkdir("existing"); d.mkdir("new");
            require(dirs.contains("/dav/new/"), "mkdir");
            byte[] payload = "测试abc".getBytes(StandardCharsets.UTF_8);
            d.put("new/照片 1.txt", new ByteArrayInputStream(payload), -1, "text/plain");
            require(Arrays.equals(payload, d.get("new/照片 1.txt", 100)), "unicode path and upload");
            fails(() -> d.get("new/照片 1.txt", 2), "bounded get");
            fails(() -> d.get("../movie.bin", 10), "traversal");
            fails(() -> d.get("%2e%2e/movie.bin", 10), "encoded traversal");
            fails(() -> d.get("/movie.bin", 10), "absolute path");
            fails(() -> d.get("new\\x", 10), "backslash");
            fails(() -> d.get("missing", 10), "not found");
            require(d.size("movie.bin") == data.length, "metadata size");
            try (Dav.Reader r = d.open("movie.bin", dir, 1024*1024)) {
                require(r.size() == data.length, "reader size");
                byte[] b = new byte[5000];
                require(r.readAt(260000, b, 13, 4000) == 4000, "cross-block read");
                require(Arrays.equals(Arrays.copyOfRange(b, 13, 4013), Arrays.copyOfRange(data, 260000, 264000)), "cross-block bytes");
                require(r.readAt(data.length-2, b, 0, 10) == 2 && b[1] == data[data.length-1], "short read");
                require(r.readAt(data.length, b, 0, 1) == -1, "EOF");
                require(r.readAt(0, b, 0, 0) == 0, "empty read");
            }
            int before = gets.get();
            try (Dav.Reader r = d.open("movie.bin", dir, 1024*1024)) {
                r.readAt(260000, new byte[4000], 0, 4000);
            }
            require(gets.get() == before, "persistent block cache");
            etag = "\"v2\"";
            try (Dav.Reader r = d.open("movie.bin", dir, 1024*1024)) {
                r.readAt(260000, new byte[4000], 0, 4000);
            }
            require(gets.get() > before, "version isolation");
            before = gets.get();
            try (Dav.Reader r = d.open("movie.bin", dir, 1024*1024)) {
                r.readAt(0, new byte[1], 0, 1);
                etag = "\"v3\"";
                fails(() -> r.readAt(600000, new byte[1], 0, 1), "version change during read");
            }
            try (Dav bob = new Dav(url(), "bob", "secret", true);
                 Dav.Reader r = bob.open("movie.bin", dir, 1024*1024)) {
                r.readAt(260000, new byte[4000], 0, 4000);
            }
            require(gets.get() > before, "account isolation");
            try (Dav.Reader r = d.open("movie.bin", dir, 1024)) {
                for (int i = 0; i < 6; i++) r.readAt(i*2048, new byte[1], 0, 1);
                require(cacheSize(dir) <= 1024, "cache budget");
            }
            noRange = true;
            try (Dav.Reader r = d.open("movie.bin", dir, 800000)) {
                byte[] b = new byte[50];
                r.readAt(400000, b, 0, b.length);
                require(Arrays.equals(b, Arrays.copyOfRange(data, 400000, 400050)), "200 full fallback");
            }
            before = gets.get();
            try (Dav.Reader r = d.open("movie.bin", dir, 800000)) { r.readAt(500000, new byte[3], 0, 3); }
            require(gets.get() == before, "full fallback cached");
            try (Dav.Reader r = d.open("movie.bin", dir, 1024)) {
                // A complete cached file from a larger budget must not defeat the current budget.
                fails(() -> r.readAt(0, new byte[1], 0, 1), "oversize fallback");
            }
            noRange = false; badRange = true; etag = "\"v4\"";
            try (Dav.Reader r = d.open("movie.bin", dir, 1024)) {
                fails(() -> r.readAt(10, new byte[3], 0, 3), "invalid Content-Range");
            }
            badRange = false; readOnly = true;
            require(d.check().contains("写入测试失败"), "read only check");
            require(deletes.get() == 1, "no delete on failed upload");
            readOnly = false;
            redirect = "https://example.com/steal";
            fails(() -> d.get("movie.bin", 100), "cross origin redirect");
            redirect = "/outside";
            fails(() -> d.get("movie.bin", 100), "outside root redirect");
            redirect = "/dav/movie.bin";
            fails(() -> d.get("movie.bin", 100), "redirect loop");
            redirect = null;
        }
        require(unexpectedAuth == 0, "authorization sent correctly");
    }
    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("yj-cache-test-").toFile();
        DavTest test = new DavTest();
        try { test.run(dir); System.out.println("DavTest passed"); }
        finally { test.server.stop(0); delete(dir); }
    }
    private static void delete(File f) {
        File[] children = f.listFiles();
        if (children != null) for (File child : children) delete(child);
        f.delete();
    }
}
