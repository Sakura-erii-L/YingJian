package com.yingjian.ar;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.MediaDataSource;
import android.net.Uri;
import android.util.Base64;
import android.widget.Toast;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.TimeUnit;
import okhttp3.*;
import okio.BufferedSink;
import org.json.JSONObject;

/** OneDrive personal app-folder storage. Network methods must run off the main thread. */
public final class Drive implements AutoCloseable {
    static final String REDIRECT = "io.yingjian.ar://oauth";
    private static final String TOKEN = "https://login.microsoftonline.com/consumers/oauth2/v2.0/token";
    private static final String SCOPE = "https://graph.microsoft.com/Files.ReadWrite.AppFolder offline_access";
    private static final String ROOT = "https://graph.microsoft.com/v1.0/me/drive/special/approot";
    private static final String SESSION = "drive.session", PENDING = "drive.pending";
    private static final Object AUTH_LOCK = new Object(), REFRESH_LOCK = new Object(), CACHE_LOCK = new Object();
    private static long authGeneration;
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final OkHttpClient HTTP = new OkHttpClient.Builder().followRedirects(false)
        .followSslRedirects(false).retryOnConnectionFailure(false).connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).build();
    private final Context context;
    private volatile boolean closed;

    public Drive(Context c) { context = c.getApplicationContext(); }
    public static boolean connected(Context c) { return !account(c).isEmpty(); }
    public static String account(Context c) {
        try { return new JSONObject(Vault.read(c, SESSION)).optString("drive", ""); }
        catch (Exception e) { return ""; }
    }
    public static void logout(Context c) {
        synchronized (AUTH_LOCK) { authGeneration++; Vault.write(c, SESSION, ""); Vault.write(c, PENDING, ""); }
    }

    private static String random() {
        byte[] b = new byte[32]; new SecureRandom().nextBytes(b);
        return Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }
    private static String digest(String s) throws IOException {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return Base64.encodeToString(d, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        } catch (Exception e) { throw new IOException("无法初始化安全校验"); }
    }
    private static boolean equal(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
    private static boolean validId(String id) {
        return id != null && id.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }
    public static void login(Activity activity, String clientId) {
        if (!validId(clientId)) {
            Toast.makeText(activity, "请输入有效的 Microsoft 应用程序客户端 ID", Toast.LENGTH_LONG).show(); return;
        }
        try {
            String verifier = random(), state = random();
            JSONObject pending = new JSONObject().put("client", clientId).put("verifier", verifier)
                .put("state", state).put("time", System.currentTimeMillis());
            synchronized (AUTH_LOCK) { authGeneration++; Vault.write(activity, PENDING, pending.toString()); }
            Uri uri = Uri.parse("https://login.microsoftonline.com/consumers/oauth2/v2.0/authorize")
                .buildUpon().appendQueryParameter("client_id", clientId)
                .appendQueryParameter("response_type", "code").appendQueryParameter("redirect_uri", REDIRECT)
                .appendQueryParameter("response_mode", "query").appendQueryParameter("scope", SCOPE)
                .appendQueryParameter("state", state).appendQueryParameter("code_challenge", digest(verifier))
                .appendQueryParameter("code_challenge_method", "S256").build();
            activity.startActivity(new Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (Exception e) {
            synchronized (AUTH_LOCK) { Vault.write(activity, PENDING, ""); }
            Toast.makeText(activity, "无法启动 Microsoft 登录", Toast.LENGTH_LONG).show();
        }
    }

    static void finishLogin(Context c, Uri uri) throws IOException {
        final JSONObject pending;
        final String code;
        final long generation;
        synchronized (AUTH_LOCK) {
            try { pending = new JSONObject(Vault.read(c, PENDING)); }
            catch (Exception e) { throw new IOException("登录请求已失效，请重新登录"); }
            if (uri == null || !"io.yingjian.ar".equals(uri.getScheme()) || !"oauth".equals(uri.getHost()) ||
                    uri.getPort() != -1 || uri.getUserInfo() != null ||
                    !(uri.getPath() == null || uri.getPath().isEmpty()) || uri.getFragment() != null ||
                    uri.getQueryParameters("state").size() != 1 ||
                    !equal(pending.optString("state"), uri.getQueryParameter("state")) ||
                    System.currentTimeMillis() - pending.optLong("time") > 600000L ||
                    System.currentTimeMillis() < pending.optLong("time"))
                throw new IOException("登录校验失败，请重新登录");
            Vault.write(c, PENDING, "");
            code = uri.getQueryParameter("code");
            if (code == null || code.isEmpty() || uri.getQueryParameters("code").size() != 1)
                throw new IOException("登录已取消或授权失败");
            generation = authGeneration;
        }
        FormBody form = new FormBody.Builder().add("client_id", pending.optString("client"))
                .add("grant_type", "authorization_code").add("code", code).add("redirect_uri", REDIRECT)
                .add("code_verifier", pending.optString("verifier")).add("scope", SCOPE).build();
        JSONObject token = token(form);
        try {
            Request req = new Request.Builder().url(ROOT).header("Authorization", "Bearer " + token.getString("access_token")).build();
            JSONObject root = json(call(req));
            JSONObject parent = root.optJSONObject("parentReference");
            String id = parent == null ? "" : parent.optString("driveId", "");
            // Some Graph responses omit parentReference for special folders.
            // The app-folder item ID remains stable within this app and account.
            if (id.isEmpty() && !root.optString("id", "").isEmpty()) id = "folder:" + root.optString("id");
            if (id.isEmpty()) throw new IOException("无法识别 OneDrive 账号");
            token.put("drive", id).put("client", pending.optString("client"));
            synchronized (AUTH_LOCK) {
                if (generation != authGeneration) throw new IOException("登录请求已取消");
                Vault.write(c, SESSION, token.toString());
            }
        } catch (Exception e) { throw new IOException("无法访问 OneDrive 应用目录，请检查授权"); }
    }

    private static JSONObject token(FormBody form) throws IOException {
        JSONObject j = json(call(new Request.Builder().url(TOKEN).post(form).build()));
        if (j.optString("access_token").isEmpty() || j.optString("refresh_token").isEmpty())
            throw new IOException("登录授权失败，请重新登录");
        try { j.put("expires_at", System.currentTimeMillis() + Math.max(0, j.optLong("expires_in")) * 1000L); }
        catch (Exception e) { throw new IOException("登录授权失败"); }
        return j;
    }

    private String access() throws IOException {
        if (closed) throw new IOException("OneDrive 连接已关闭");
        synchronized (REFRESH_LOCK) {
            final String original;
            JSONObject s;
            try { original = Vault.read(context, SESSION); s = new JSONObject(original); }
            catch (Exception e) { throw new IOException("请先连接 OneDrive"); }
            if (s.optString("drive").isEmpty() || !validId(s.optString("client")) ||
                    s.optString("refresh_token").isEmpty()) throw new IOException("请先连接 OneDrive");
            if (s.optLong("expires_at") > System.currentTimeMillis() + 60000L &&
                    !s.optString("access_token").isEmpty()) return s.optString("access_token");
            FormBody form = new FormBody.Builder().add("client_id", s.optString("client"))
                .add("grant_type", "refresh_token").add("refresh_token", s.optString("refresh_token"))
                .add("scope", SCOPE).build();
            JSONObject refreshed = token(form);
            try { refreshed.put("drive", s.getString("drive")).put("client", s.getString("client")); }
            catch (Exception e) { throw new IOException("无法保存登录状态"); }
            synchronized (AUTH_LOCK) {
                if (!original.equals(Vault.read(context, SESSION)))
                    throw new IOException("OneDrive 登录状态已变化，请重试");
                Vault.write(context, SESSION, refreshed.toString());
            }
            return refreshed.optString("access_token");
        }
    }
    private static Response call(Request req) throws IOException {
        try { return HTTP.newCall(req).execute(); }
        catch (IOException | RuntimeException e) { throw new IOException("无法连接 OneDrive，请检查网络"); }
    }
    private static IOException error(int code) {
        if (code == 401 || code == 403) return new IOException("OneDrive 授权不足或已过期，请重新登录");
        if (code == 404) return new IOException("OneDrive 文件或目录不存在");
        if (code == 409 || code == 412) return new IOException("OneDrive 目标已存在或版本已变化");
        return new IOException("OneDrive 返回错误（HTTP " + code + "）");
    }
    private static byte[] bounded(Response r, int max) throws IOException {
        if (r.body() == null || r.body().contentLength() > max) throw new IOException("OneDrive 文件超过大小限制");
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(max, 8192));
        try {
            InputStream in = r.body().byteStream(); byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) != -1;) {
                if ((long)out.size() + n > max) throw new IOException();
                out.write(b, 0, n);
            }
        } catch (IOException e) { throw new IOException("读取 OneDrive 文件失败或超过大小限制"); }
        return out.toByteArray();
    }
    private static JSONObject json(Response response) throws IOException {
        try (Response r = response) {
            if (!r.isSuccessful()) throw error(r.code());
            try { return new JSONObject(new String(bounded(r, 1024*1024), StandardCharsets.UTF_8)); }
            catch (org.json.JSONException e) { throw new IOException("OneDrive 返回的数据格式无效"); }
        }
    }
    private Request.Builder graph(String url) throws IOException {
        return new Request.Builder().url(url).header("Authorization", "Bearer " + access());
    }

    // Only relative, literal path segments are accepted. Graph path delimiters are never user-controlled.
    private static String encoded(String rel) throws IOException {
        if (rel == null || rel.isEmpty() || rel.startsWith("/") || rel.endsWith("/"))
            throw new IOException("OneDrive 路径无效");
        StringBuilder path = new StringBuilder();
        for (String part : rel.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..") ||
                    part.matches("(?i).*%(?:2e|2f|5c).*"))
                throw new IOException("OneDrive 路径包含不安全的片段");
            for (int i=0; i<part.length(); i++)
                if (Character.isISOControl(part.charAt(i)) || "\\:*?\"<>|".indexOf(part.charAt(i)) >= 0) throw new IOException("OneDrive 路径无效");
            String seg = HttpUrl.parse("https://graph.microsoft.com/").newBuilder()
                .addPathSegment(part).build().encodedPath().substring(1);
            path.append('/').append(seg);
        }
        return path.toString();
    }
    private static String item(String rel) throws IOException { return ROOT + ":" + encoded(rel); }
    private static String content(String rel) throws IOException { return item(rel) + ":/content"; }
    private JSONObject metadata(String rel) throws IOException { return json(call(graph(item(rel)).get().build())); }
    public long size(String rel) throws IOException {
        long n = metadata(rel).optLong("size", -1);
        if (n < 0) throw new IOException("OneDrive 未提供文件大小"); return n;
    }
    public void mkdir(String rel) throws IOException {
        encoded(rel);
        int slash = rel.lastIndexOf('/');
        String parent = slash < 0 ? ROOT : item(rel.substring(0, slash)) + ":";
        String name = rel.substring(slash+1);
        JSONObject body;
        try { body = new JSONObject().put("name", name).put("folder", new JSONObject())
            .put("@microsoft.graph.conflictBehavior", "fail"); }
        catch (Exception e) { throw new IOException("目录名称无效"); }
        try (Response r = call(graph(parent + "/children")
                .post(RequestBody.create(JSON, body.toString())).build())) {
            if (r.code() == 409) {
                if (!metadata(rel).has("folder")) throw new IOException("目标已存在且不是目录");
            } else if (!r.isSuccessful()) throw error(r.code());
        }
    }

    public void put(String rel, InputStream input, long size, String mime) throws IOException {
        encoded(rel);
        if (input == null || size < -1) throw new IOException("上传参数无效");
        if (size == -1) {
            File temp = File.createTempFile("drive-upload-", ".tmp", context.getCacheDir());
            try {
                long n = 0;
                try (OutputStream out = new FileOutputStream(temp)) {
                    byte[] b = new byte[65536];
                    for (int k; (k = input.read(b)) != -1;) {
                        n += k; if (n > 1024L*1024*1024) throw new IOException("未知大小文件超过 1 GB 限制");
                        out.write(b,0,k);
                    }
                }
                try (InputStream in = new FileInputStream(temp)) { put(rel, in, n, mime); }
            } finally { temp.delete(); }
            return;
        }
        if (size > 250L * 1024 * 1024) { uploadSession(rel, input, size); return; }
        final MediaType type = MediaType.parse(mime == null ? "application/octet-stream" : mime);
        if (type == null) throw new IOException("文件类型无效");
        RequestBody body = new RequestBody() {
            private final java.util.concurrent.atomic.AtomicBoolean used = new java.util.concurrent.atomic.AtomicBoolean();
            @Override public MediaType contentType() { return type; }
            @Override public long contentLength() { return size; }
            @Override public void writeTo(BufferedSink sink) throws IOException {
                if (!used.compareAndSet(false, true)) throw new IOException("请重新打开上传文件后重试");
                byte[] b = new byte[65536]; long remaining = size;
                while (remaining > 0) {
                    int n = input.read(b, 0, (int)Math.min(b.length, remaining));
                    if (n < 0) throw new IOException("上传文件长度不足");
                    if (n == 0) continue;
                    sink.write(b,0,n); remaining -= n;
                }
            }
        };
        try (Response r = call(graph(content(rel)).put(body).build())) {
            if (!r.isSuccessful()) throw error(r.code());
        }
    }
    private static HttpUrl secureUrl(String url) throws IOException {
        HttpUrl u = url == null ? null : HttpUrl.parse(url);
        if (u == null || !u.isHttps() || !u.username().isEmpty() || !u.password().isEmpty())
            throw new IOException("OneDrive 返回了不安全的传输地址");
        return u;
    }
    private void uploadSession(String rel, InputStream input, long size) throws IOException {
        JSONObject payload = new JSONObject();
        try { payload.put("item", new JSONObject().put("@microsoft.graph.conflictBehavior", "replace")); }
        catch (Exception e) { throw new IOException("无法创建上传会话"); }
        JSONObject session = json(call(graph(item(rel) + ":/createUploadSession")
            .post(RequestBody.create(JSON, payload.toString())).build()));
        HttpUrl upload = secureUrl(session.optString("uploadUrl"));
        byte[] buf = new byte[10 * 320 * 1024]; long offset = 0;
        while (offset < size) {
            int count = (int)Math.min(buf.length, size-offset);
            new DataInputStream(input).readFully(buf, 0, count);
            RequestBody body = RequestBody.create(MediaType.parse("application/octet-stream"), buf, 0, count);
            Request req = new Request.Builder().url(upload).header("Content-Range",
                "bytes " + offset + "-" + (offset+count-1) + "/" + size).put(body).build();
            try (Response r = call(req)) {
                if (offset+count < size ? r.code() != 202 : !(r.code() == 200 || r.code() == 201))
                    throw error(r.code());
            }
            offset += count;
        }
    }

    private static Response download(String address) throws IOException {
        HttpUrl url = secureUrl(address);
        for (int i=0; i<5; i++) {
            // Download URLs are preauthenticated. Never attach the Graph bearer token.
            Response r = call(new Request.Builder().url(url).header("Accept-Encoding", "identity").get().build());
            if (r.code() != 301 && r.code() != 302 && r.code() != 303 && r.code() != 307 && r.code() != 308)
                return r;
            String location = r.header("Location");
            HttpUrl next = location == null ? null : url.resolve(location);
            r.close();
            if (next == null) throw new IOException("OneDrive 下载重定向无效");
            url = secureUrl(next.toString());
        }
        throw new IOException("OneDrive 下载重定向次数过多");
    }
    public byte[] get(String rel, int maxBytes) throws IOException {
        if (maxBytes < 0) throw new IOException("读取大小限制无效");
        JSONObject meta = metadata(rel);
        long n = meta.optLong("size", -1);
        if (n < 0 || n > maxBytes) throw new IOException("OneDrive 文件超过大小限制");
        try (Response r = download(meta.optString("@microsoft.graph.downloadUrl"))) {
            if (r.code() != 200) throw error(r.code());
            byte[] result = bounded(r, maxBytes);
            if (result.length != n) throw new IOException("OneDrive 文件大小已变化");
            return result;
        }
    }

    /** Full-file fallback bounded by maxCacheBytes. The returned source owns its file handle. */
    public MediaDataSource open(String rel, File cacheDir, long maxCacheBytes) throws IOException {
        if (cacheDir == null || maxCacheBytes < 0) throw new IOException("缓存参数无效");
        String account = account(context);
        if (account.isEmpty()) throw new IOException("请先连接 OneDrive");
        JSONObject meta = metadata(rel);
        if (!account.equals(account(context))) throw new IOException("OneDrive 账号已变化，请重新打开");
        long size = meta.optLong("size", -1);
        if (size < 0 || size > maxCacheBytes)
            throw new IOException("OneDrive 完整文件超过缓存预算");
        String version = meta.optString("eTag", "");
        if (version.isEmpty()) version = random();
        String key = digest(account + "\n" + rel + "\n" + version + "\n" + size);
        File dir = new File(cacheDir, "yingjian-drive-v1"), target = new File(dir, key + ".cache");
        synchronized (CACHE_LOCK) {
            if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())
                throw new IOException("无法创建 OneDrive 缓存目录");
            prune(dir, maxCacheBytes, target);
            if (!target.isFile() || target.length() != size) {
                if (target.exists() && !target.delete()) throw new IOException("无法清理 OneDrive 缓存");
                prune(dir, maxCacheBytes-size, null);
                File temp = File.createTempFile("drive-", ".tmp", dir);
                try {
                    try (Response r = download(meta.optString("@microsoft.graph.downloadUrl"))) {
                        if (r.code() != 200) throw error(r.code());
                        String encoding = r.header("Content-Encoding");
                        if (encoding != null && !encoding.equalsIgnoreCase("identity"))
                            throw new IOException("OneDrive 返回了压缩文件");
                        if (r.body() == null || (r.body().contentLength() >= 0 && r.body().contentLength() != size))
                            throw new IOException("OneDrive 文件大小已变化");
                        try (OutputStream out = new FileOutputStream(temp)) {
                            InputStream in = r.body().byteStream();
                            byte[] buf = new byte[65536]; long total = 0;
                            for (int n; (n=in.read(buf)) != -1;) {
                                if (n > size-total) throw new IOException("OneDrive 文件大小已变化");
                                out.write(buf,0,n); total += n;
                            }
                            if (total != size) throw new IOException("OneDrive 文件大小已变化");
                        } catch (IOException e) { throw new IOException("下载 OneDrive 文件失败或文件大小已变化"); }
                    }
                    if (!temp.renameTo(target)) throw new IOException("无法保存 OneDrive 缓存");
                } finally { temp.delete(); }
            }
            target.setLastModified(System.currentTimeMillis());
            return new FileSource(target, size);
        }
    }
    private static void prune(File dir, long budget, File keep) throws IOException {
        File[] files = dir.listFiles((d,n) -> n.matches("[A-Za-z0-9_-]{43}\\.cache"));
        if (files == null) throw new IOException("无法访问 OneDrive 缓存");
        Arrays.sort(files, (a,b) -> Long.compare(a.lastModified(), b.lastModified()));
        long total = 0;
        for (File f : files) total += f.length();
        for (File f : files) {
            if (total <= budget) break;
            if (f.equals(keep)) continue;
            long size = f.length();
            if (f.delete()) total -= size;
        }
        if (total > budget) throw new IOException("无法释放足够的 OneDrive 缓存空间");
    }
    private static final class FileSource extends MediaDataSource {
        private final RandomAccessFile file;
        private final long length;
        private boolean closed;
        FileSource(File f, long n) throws IOException { file = new RandomAccessFile(f, "r"); length = n; }
        @Override public synchronized int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
            if (closed) throw new IOException("媒体读取器已关闭");
            if (buffer == null || offset < 0 || size < 0 || offset > buffer.length-size || position < 0)
                throw new IndexOutOfBoundsException();
            if (size == 0) return 0;
            if (position >= length) return -1;
            file.seek(position);
            return file.read(buffer, offset, (int)Math.min((long)size, length-position));
        }
        @Override public long getSize() { return length; }
        @Override public synchronized void close() throws IOException {
            if (!closed) { closed = true; file.close(); }
        }
    }
    @Override public void close() { closed = true; }
}
