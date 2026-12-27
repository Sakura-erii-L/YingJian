package com.yingjian.ar;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.HttpUrl;
import org.json.JSONObject;

public final class BaiduAuthTest {
    private static final ExecutorService WORK = Executors.newCachedThreadPool();
    private static final AtomicInteger REQUESTS = new AtomicInteger();
    private static final AtomicInteger REDIRECTS = new AtomicInteger();
    private static final AtomicReference<String> QUERY = new AtomicReference<>();
    private static final AtomicReference<String> BODY = new AtomicReference<>();
    private static final AtomicInteger STATUS = new AtomicInteger(200);
    private static HttpUrl endpoint;

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    private static void token(HttpExchange exchange) throws java.io.IOException {
        REQUESTS.incrementAndGet();
        QUERY.set(exchange.getRequestURI().getRawQuery());
        if (STATUS.get() == 302) exchange.getResponseHeaders().set("Location", "/redirected");
        byte[] body = BODY.get().getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(STATUS.get(), body.length);
        try (OutputStream out = exchange.getResponseBody()) { out.write(body); }
    }

    private static BaiduAuth session() throws Exception {
        return new BaiduAuth("test-app", "test-secret",
                new InetSocketAddress("127.0.0.1", 0), endpoint);
    }

    private static HttpUrl auth(BaiduAuth session) {
        HttpUrl url = HttpUrl.parse(session.url());
        check(url != null && url.isHttps() && url.host().equals("pan.baidu.com"), "authorization endpoint");
        check("directory".equals(url.queryParameter("authorization_type")), "directory authorization");
        check("code".equals(url.queryParameter("response_type")), "code response");
        check("basic,netdisk".equals(url.queryParameter("scope")), "scope");
        check(url.queryParameter("state").length() == 64, "random state");
        check(!session.url().contains("test-secret"), "secret absent from URL");
        return url;
    }

    private static String callback(HttpUrl auth, String query, String host) throws Exception {
        HttpUrl redirect = HttpUrl.parse(auth.queryParameter("redirect_uri"));
        try (Socket socket = new Socket("127.0.0.1", redirect.port())) {
            socket.setSoTimeout(5000);
            String request = "GET /oauth/callback?" + query + " HTTP/1.1\r\nHost: "
                    + (host == null ? "127.0.0.1:" + redirect.port() : host) + "\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            InputStream in = socket.getInputStream();
            byte[] buffer = new byte[1024];
            int n;
            while ((n = in.read(buffer)) != -1) bytes.write(buffer, 0, n);
            return new String(bytes.toByteArray(), StandardCharsets.US_ASCII);
        }
    }

    private static void success() throws Exception {
        try (BaiduAuth session = session()) {
            HttpUrl auth = auth(session);
            String state = auth.queryParameter("state");
            String redirect = auth.queryParameter("redirect_uri");
            JSONObject data = new JSONObject().put("access_token", "fake-token").put("expires_in", 3600)
                    .put("authorized_paths", new org.json.JSONArray().put("/").put("/Photos"))
                    .put("redirect_uri", redirect + "?state=" + state);
            BODY.set(new JSONObject().put("errno", 0).put("data", data).toString());
            STATUS.set(200);
            Future<JSONObject> result = WORK.submit(() -> session.await());
            check(callback(auth, "state=wrong&code=abc", null).startsWith("HTTP/1.1 400"), "wrong state");
            check(callback(auth, "state=" + state + "&code=abc", "localhost:8787").startsWith("HTTP/1.1 400"), "wrong host");
            check(callback(auth, "state=" + state + "&code=abc&code=def", null).startsWith("HTTP/1.1 400"), "duplicate code");
            check(callback(auth, "state=" + state + "&code=%ZZ", null).startsWith("HTTP/1.1 400"), "bad escape");
            check(callback(auth, "state=" + state + "&code=abc&error=denied", null).startsWith("HTTP/1.1 400"), "mixed result");
            check(callback(auth, "state=" + state + "&code=one%2Btime", null).startsWith("HTTP/1.1 200"), "valid callback");
            JSONObject token = result.get(5, TimeUnit.SECONDS);
            check("fake-token".equals(token.getString("access_token")), "token");
            check(token.getLong("expires_in") == 3600, "expiry");
            check("/Photos".equals(token.getJSONArray("authorized_paths").getString(0)), "dedicated path first");
            HttpUrl sent = HttpUrl.parse("http://localhost/?" + QUERY.get());
            check("token".equals(sent.queryParameter("method")), "exchange method");
            check("test-secret".equals(sent.queryParameter("client_secret")), "exchange secret");
            check("one+time".equals(sent.queryParameter("code")), "exchange code");
            check(redirect.equals(sent.queryParameter("redirect_uri")), "exchange redirect");
            check(state.equals(sent.queryParameter("state")), "exchange state");
            try { session.await(); throw new AssertionError("reuse"); }
            catch (java.io.IOException expected) { }
        }
    }

    private static void failure(String body, int status) throws Exception {
        BODY.set(body);
        STATUS.set(status);
        try (BaiduAuth session = session()) {
            HttpUrl auth = auth(session);
            Future<Boolean> failed = WORK.submit(() -> {
                try { session.await(); return false; }
                catch (java.io.IOException expected) {
                    return !expected.getMessage().contains("test-secret") && !expected.getMessage().contains("fake-token");
                }
            });
            callback(auth, "state=" + auth.queryParameter("state") + "&code=abc", null);
            check(failed.get(5, TimeUnit.SECONDS), "service failure");
        }
    }

    private static void deniedAndCancel() throws Exception {
        int before = REQUESTS.get();
        try (BaiduAuth session = session()) {
            HttpUrl auth = auth(session);
            Future<Boolean> failed = WORK.submit(() -> {
                try { session.await(); return false; }
                catch (java.io.IOException expected) { return true; }
            });
            callback(auth, "state=" + auth.queryParameter("state") + "&error=access_denied", null);
            check(failed.get(5, TimeUnit.SECONDS), "denied");
        }
        try (BaiduAuth session = session()) {
            Future<Boolean> failed = WORK.submit(() -> {
                try { session.await(); return false; }
                catch (java.io.IOException expected) { return true; }
            });
            session.close();
            check(failed.get(5, TimeUnit.SECONDS), "cancel");
        }
        check(REQUESTS.get() == before, "no exchange for denial or cancellation");
    }

    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", BaiduAuthTest::token);
        server.createContext("/redirected", exchange -> {
            REDIRECTS.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        endpoint = HttpUrl.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/token");
        try {
            success();
            failure("{\"errno\":1,\"data\":{\"access_token\":\"fake-token\",\"expires_in\":3600}}", 200);
            failure("{\"access_token\":\"fake-token\",\"expires_in\":0}", 200);
            failure("{\"access_token\":\"fake-token\",\"expires_in\":3600,\"redirect_uri\":\"http://evil.test/\"}", 200);
            failure("{\"data\":null}", 200);
            failure("not json", 200);
            failure("{}", 302);
            check(REDIRECTS.get() == 0, "no redirect followed");
            deniedAndCancel();
            System.out.println("BaiduAuth local tests passed");
        } finally {
            server.stop(0);
            WORK.shutdownNow();
        }
    }
}
