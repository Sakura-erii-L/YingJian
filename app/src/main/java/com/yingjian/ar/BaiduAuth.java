package com.yingjian.ar;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** One-use Baidu directory authorization session. Call close to cancel a pending session. */
public final class BaiduAuth implements Closeable {
    public static final String REDIRECT = "http://127.0.0.1:8787/oauth/callback";
    private static final HttpUrl AUTHORIZE = HttpUrl.parse("https://pan.baidu.com/union/oauth/authorize");
    private static final HttpUrl TOKEN = HttpUrl.parse("https://pan.baidu.com/xpan/oauth/get");
    private static final String PATH = "/oauth/callback";
    private static final int MAX_HEADER = 8192;
    private static final int MAX_BODY = 1024 * 1024;
    private static final long WAIT_NANOS = TimeUnit.MINUTES.toNanos(3);
    private final String appKey;
    private String secret;
    private final String state;
    private final String redirect;
    private final String authorizationUrl;
    private final HttpUrl tokenEndpoint;
    private final ServerSocket listener;
    private final OkHttpClient http;
    private final long deadline;
    private final AtomicBoolean used = new AtomicBoolean();
    private volatile boolean closed;
    private volatile Socket activeSocket;
    private volatile Call activeCall;

    public BaiduAuth(String appKey, String secretKey) throws IOException {
        this(appKey, secretKey, new InetSocketAddress("127.0.0.1", 8787), TOKEN);
    }

    // Package-private injection for local tests. Never use a non-loopback HTTP endpoint.
    BaiduAuth(String appKey, String secretKey, InetSocketAddress address, HttpUrl tokenEndpoint)
            throws IOException {
        if (appKey == null || secretKey == null || appKey.trim().isEmpty() || secretKey.trim().isEmpty()
                || appKey.indexOf('\n') >= 0 || appKey.indexOf('\r') >= 0
                || secretKey.indexOf('\n') >= 0 || secretKey.indexOf('\r') >= 0) {
            throw new IOException("请填写百度应用的 App Key 和 Secret Key。");
        }
        if (address == null || address.getAddress() == null || !address.getAddress().getHostAddress().equals("127.0.0.1")
                || tokenEndpoint == null || !(tokenEndpoint.isHttps() || "127.0.0.1".equals(tokenEndpoint.host()))
                || tokenEndpoint.encodedQuery() != null || tokenEndpoint.fragment() != null
                || !tokenEndpoint.username().isEmpty() || !tokenEndpoint.password().isEmpty()) {
            throw new IOException("授权地址无效。");
        }
        this.appKey = appKey.trim();
        this.secret = secretKey.trim();
        this.tokenEndpoint = tokenEndpoint;
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        StringBuilder stateString = new StringBuilder(64);
        for (byte b : random) stateString.append(String.format(java.util.Locale.US, "%02x", b & 255));
        this.state = stateString.toString();
        ServerSocket server = new ServerSocket();
        try {
            server.setReuseAddress(false);
            server.bind(address, 4);
            server.setSoTimeout(500);
        } catch (IOException e) {
            try { server.close(); } catch (IOException ignored) { }
            throw new IOException("无法启动本机授权回调，请检查 8787 端口是否被占用。");
        }
        this.listener = server;
        this.redirect = "http://127.0.0.1:" + server.getLocalPort() + PATH;
        this.authorizationUrl = AUTHORIZE.newBuilder()
                .addQueryParameter("authorization_type", "directory")
                .addQueryParameter("client_id", this.appKey)
                .addQueryParameter("redirect_uri", redirect)
                .addQueryParameter("response_type", "code")
                .addQueryParameter("scope", "basic,netdisk")
                .addQueryParameter("state", state).build().toString();
        this.http = new OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS).writeTimeout(15, TimeUnit.SECONDS).build();
        this.deadline = System.nanoTime() + WAIT_NANOS;
    }

    public String url() { return authorizationUrl; }

    /** Wait at most three minutes for a valid callback, then exchange its one-time code. */
    public JSONObject await() throws IOException {
        if (!used.compareAndSet(false, true)) throw new IOException("此授权请求已使用，请重新授权。");
        try {
            String code = null;
            while (!closed && System.nanoTime() < deadline) {
                Socket socket;
                try {
                    socket = listener.accept();
                } catch (SocketTimeoutException timeout) {
                    continue;
                } catch (IOException e) {
                    throw new IOException(closed ? "授权已取消。" : "本机授权回调失败，请重试。");
                }
                activeSocket = socket;
                try {
                    if (closed) throw new IOException("授权已取消。");
                    socket.setSoTimeout(2000);
                    Map<String, String> query = readCallback(socket);
                    if (query == null) {
                        respond(socket, 400, "Invalid callback.");
                        continue;
                    }
                    if (query.containsKey("error")) {
                        respond(socket, 200, "Authorization denied. You may close this window.");
                        throw new Denied();
                    }
                    code = query.get("code");
                    respond(socket, 200, "Authorization received. You may close this window.");
                    break;
                } catch (Denied denied) {
                    throw new IOException("百度授权未完成，请重试。");
                } catch (IOException e) {
                    if (closed) throw new IOException("授权已取消。");
                    // An incomplete or malformed connection must not consume the session.
                    if (code != null) break;
                } finally {
                    activeSocket = null;
                    try { socket.close(); } catch (IOException ignored) { }
                }
            }
            if (code == null) throw new IOException(closed ? "授权已取消。" : "授权等待超时，请重新授权。");
            try { listener.close(); } catch (IOException ignored) { }
            if (closed) throw new IOException("授权已取消。");
            return exchange(code);
        } finally {
            close();
        }
    }

    private static final class Denied extends IOException { }

    // Accept only a bounded HTTP origin-form request with the exact local Host and state.
    private Map<String, String> readCallback(Socket socket) throws IOException {
        InputStream in = socket.getInputStream();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int match = 0;
        while (bytes.size() < MAX_HEADER) {
            if (closed || System.nanoTime() >= deadline) return null;
            int b = in.read();
            if (b < 0 || b > 127 || b == 0) return null;
            bytes.write(b);
            if ((match == 0 || match == 2) && b == '\r') match++;
            else if ((match == 1 || match == 3) && b == '\n') match++;
            else match = b == '\r' ? 1 : 0;
            if (match == 4) break;
        }
        if (match != 4) return null;
        String[] lines = new String(bytes.toByteArray(), StandardCharsets.US_ASCII).split("\r\n", -1);
        if (lines.length < 3) return null;
        String[] request = lines[0].split(" ", -1);
        if (request.length != 3 || !"GET".equals(request[0])
                || !("HTTP/1.1".equals(request[2]) || "HTTP/1.0".equals(request[2]))
                || !request[1].startsWith(PATH + "?") || request[1].indexOf('#') >= 0) return null;
        String host = null;
        for (int i = 1; i < lines.length - 2; i++) {
            int colon = lines[i].indexOf(':');
            if (colon <= 0) return null;
            String name = lines[i].substring(0, colon);
            if (!name.matches("[A-Za-z0-9!#$%&'*+.^_`|~-]+")) return null;
            if ("Host".equalsIgnoreCase(name)) {
                if (host != null) return null;
                host = lines[i].substring(colon + 1).trim();
            }
        }
        if (!("127.0.0.1:" + listener.getLocalPort()).equalsIgnoreCase(host)) return null;
        Map<String, String> query = new HashMap<>();
        String raw = request[1].substring(PATH.length() + 1);
        if (raw.length() > 8192 || raw.isEmpty()) return null;
        String[] pairs = raw.split("&", -1);
        if (pairs.length > 32) return null;
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq <= 0) return null;
            String key = decode(pair.substring(0, eq));
            String value = decode(pair.substring(eq + 1));
            if (key == null || value == null || key.isEmpty() || query.containsKey(key)) return null;
            query.put(key, value);
        }
        String received = query.get("state");
        if (received == null || !MessageDigest.isEqual(state.getBytes(StandardCharsets.UTF_8),
                received.getBytes(StandardCharsets.UTF_8))) return null;
        String code = query.get("code");
        String error = query.get("error");
        if ((code == null) == (error == null)) return null;
        if (code != null && (code.trim().isEmpty() || code.length() > 4096)) return null;
        if (error != null && (error.trim().isEmpty() || error.length() > 256)) return null;
        return query;
    }

    private static String decode(String value) {
        try {
            // URLDecoder accepts malformed UTF-8 by replacement. Reject replacement and controls.
            String decoded = URLDecoder.decode(value, "UTF-8");
            for (int i = 0; i < decoded.length(); i++) {
                char c = decoded.charAt(i);
                if (c < 32 || c == 127 || c == '\ufffd') return null;
            }
            return decoded;
        } catch (Exception e) { return null; }
    }

    private static void respond(Socket socket, int status, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.US_ASCII);
        String head = "HTTP/1.1 " + status + (status == 200 ? " OK" : " Bad Request")
                + "\r\nContent-Type: text/plain; charset=utf-8\r\nCache-Control: no-store"
                + "\r\nContent-Security-Policy: default-src 'none'; frame-ancestors 'none'"
                + "\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff"
                + "\r\nConnection: close\r\nContent-Length: " + body.length + "\r\n\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private JSONObject exchange(String code) throws IOException {
        String key = secret;
        if (key == null || closed) throw new IOException("授权已取消。");
        HttpUrl endpoint = tokenEndpoint.newBuilder().addQueryParameter("method", "token")
                .addQueryParameter("client_id", appKey).addQueryParameter("client_secret", key)
                .addQueryParameter("code", code).addQueryParameter("redirect_uri", redirect)
                .addQueryParameter("state", state).build();
        Request request = new Request.Builder().url(endpoint).header("Accept", "application/json")
                .header("User-Agent", "YingJian/1.0").build();
        Call call = http.newCall(request);
        activeCall = call;
        try {
            if (closed) { call.cancel(); throw new IOException("授权已取消。"); }
            try (Response response = call.execute()) {
                if (!response.isSuccessful() || response.body() == null)
                    throw new IOException("百度令牌交换失败，请检查应用配置后重试。");
                String body = readLimited(response.body());
                return normalize(new JSONObject(body));
            }
        } catch (Exception e) {
            // Do not propagate network exceptions, URLs, service bodies or secrets to the UI.
            if (closed) throw new IOException("授权已取消。");
            throw new IOException("百度令牌交换失败，请检查应用配置或网络后重试。");
        } finally {
            activeCall = null;
        }
    }

    private static String readLimited(ResponseBody body) throws IOException {
        if (body.contentLength() > MAX_BODY) throw new IOException("响应过大。");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = body.byteStream()) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                if (out.size() + n > MAX_BODY) throw new IOException("响应过大。");
                out.write(buffer, 0, n);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private JSONObject normalize(JSONObject envelope) throws JSONException, IOException {
        if (envelope.has("errno") && integerValue(envelope.opt("errno"), Long.MIN_VALUE) != 0)
            throw new IOException("授权失败。");
        if (envelope.has("error") && !envelope.isNull("error")
                && !envelope.optString("error", "").isEmpty()) throw new IOException("授权失败。");
        JSONObject payload = envelope.has("data") ? envelope.optJSONObject("data") : envelope;
        if (payload == null) throw new IOException("授权响应无效。");
        if (payload != envelope && payload.has("errno") && integerValue(payload.opt("errno"), Long.MIN_VALUE) != 0)
            throw new IOException("授权失败。");
        Object rawToken = payload.opt("access_token");
        String token = rawToken instanceof String ? ((String) rawToken).trim() : "";
        long expires = integerValue(payload.opt("expires_in"), 0);
        if (token.isEmpty() || token.length() > 8192 || !plainText(token)
                || expires <= 0 || expires > 100L * 366 * 24 * 60 * 60)
            throw new IOException("授权响应无效。");
        if (payload.has("redirect_uri") && !payload.isNull("redirect_uri")) {
            String returned = payload.optString("redirect_uri", "");
            if (!returned.isEmpty()) {
                try {
                    URI uri = new URI(returned);
                    if (!"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost())
                            || uri.getPort() != listener.getLocalPort() || !PATH.equals(uri.getRawPath())
                            || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                            || uri.getRawQuery() == null) throw new IOException("授权响应无效。");
                    String[] parts = uri.getRawQuery().split("&", -1);
                    String found = null;
                    for (String part : parts) {
                        int eq = part.indexOf('=');
                        if (eq > 0 && "state".equals(decode(part.substring(0, eq)))) {
                            if (found != null) throw new IOException("授权响应无效。");
                            found = decode(part.substring(eq + 1));
                            if (found == null) throw new IOException("授权响应无效。");
                        }
                    }
                    if (found == null || !MessageDigest.isEqual(state.getBytes(StandardCharsets.UTF_8),
                            found.getBytes(StandardCharsets.UTF_8))) throw new IOException("授权响应无效。");
                } catch (java.net.URISyntaxException e) { throw new IOException("授权响应无效。"); }
            }
        }
        JSONObject result = new JSONObject();
        result.put("access_token", token);
        result.put("expires_in", expires);
        JSONArray paths = payload.optJSONArray("authorized_paths");
        if (paths != null) {
            JSONArray ordered = new JSONArray();
            for (int pass = 0; pass < 2; pass++) {
                for (int i = 0; i < paths.length(); i++) {
                    Object item = paths.opt(i);
                    if (!(item instanceof String)) continue;
                    String path = (String) item;
                    if (!path.startsWith("/") || path.length() > 4096 || !plainText(path)) continue;
                    boolean root = "/".equals(path);
                    if ((pass == 0 && !root) || (pass == 1 && root)) ordered.put(path);
                }
            }
            result.put("authorized_paths", ordered);
        }
        return result;
    }

    private static boolean plainText(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 32 || c == 127 || c == '\ufffd') return false;
        }
        return true;
    }

    private static long integerValue(Object value, long fallback) {
        if (!(value instanceof Number) && !(value instanceof String)) return fallback;
        String text = value.toString();
        if (!text.matches("-?[0-9]+")) return fallback;
        try { return Long.parseLong(text); }
        catch (NumberFormatException e) { return fallback; }
    }

    /** Cancel a pending wait or exchange and release the loopback port. */
    @Override public void close() {
        closed = true;
        secret = null;
        Call call = activeCall;
        if (call != null) call.cancel();
        Socket socket = activeSocket;
        if (socket != null) try { socket.close(); } catch (IOException ignored) { }
        try { listener.close(); } catch (IOException ignored) { }
    }
}
