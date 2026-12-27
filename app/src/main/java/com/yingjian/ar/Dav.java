package com.yingjian.ar;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.SAXParserFactory;
import okhttp3.*;
import okio.BufferedSink;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.helpers.DefaultHandler;

/** A scoped WebDAV client. The caller owns upload streams and must close readers. */
public final class Dav implements AutoCloseable {
    private static final int XML_LIMIT = 1024 * 1024;
    private static final int BLOCK = 256 * 1024;
    private static final Object DISK_LOCK = new Object();
    private static final Pattern RANGE = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final MediaType XML = MediaType.parse("application/xml; charset=utf-8");
    private static final byte[] PROPS = ("<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
        "<d:propfind xmlns:d=\"DAV:\"><d:prop><d:resourcetype/><d:getcontentlength/>" +
        "<d:getetag/><d:getlastmodified/></d:prop></d:propfind>").getBytes(StandardCharsets.UTF_8);
    private final HttpUrl base;
    private final String authorization, account;
    private final OkHttpClient client;
    private volatile boolean closed;

    public Dav(String httpsBaseUrl, String username, String password) {
        this(httpsBaseUrl, username, password, false);
    }

    // Tests may use an HTTP server bound to the IPv4 loopback address only.
    Dav(String url, String username, String password, boolean testLoopback) {
        HttpUrl parsed = url == null ? null : HttpUrl.parse(url);
        if (parsed == null || !(parsed.isHttps() ||
                (testLoopback && parsed.scheme().equals("http") && parsed.host().equals("127.0.0.1"))) ||
                !parsed.username().isEmpty() || !parsed.password().isEmpty() ||
                parsed.query() != null || parsed.fragment() != null)
            throw new IllegalArgumentException("请输入不含账号、查询参数或片段的 HTTPS 网盘地址");
        base = parsed.encodedPath().endsWith("/") ? parsed : parsed.newBuilder().addPathSegment("").build();
        if (username == null || password == null || username.indexOf(':') >= 0 ||
                username.indexOf('\r') >= 0 || username.indexOf('\n') >= 0 ||
                password.indexOf('\r') >= 0 || password.indexOf('\n') >= 0)
            throw new IllegalArgumentException("账号或密码格式无效");
        authorization = Credentials.basic(username, password, StandardCharsets.UTF_8);
        account = hash(base.toString() + "\n" + username);
        client = new OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(45, java.util.concurrent.TimeUnit.SECONDS).build();
    }

    private HttpUrl path(String rel, boolean collection) throws IOException {
        if (rel == null) throw new IOException("网盘路径无效");
        if (rel.isEmpty()) return base;
        if (rel.startsWith("/") || rel.endsWith("/") || rel.indexOf('\\') >= 0)
            throw new IOException("网盘路径无效");
        HttpUrl.Builder b = base.newBuilder();
        for (String part : rel.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..") ||
                    part.matches("(?i).*%(?:2e|2f|5c).*"))
                throw new IOException("网盘路径包含不安全的片段");
            for (int i = 0; i < part.length(); i++)
                if (Character.isISOControl(part.charAt(i))) throw new IOException("网盘路径包含控制字符");
            b.addPathSegment(part);
        }
        if (collection) b.addPathSegment("");
        return b.build();
    }

    private Request.Builder request(HttpUrl url) {
        return new Request.Builder().url(url).header("Authorization", authorization)
            .header("Accept-Encoding", "identity");
    }

    private Response execute(Request request) throws IOException {
        if (closed) throw new IOException("网盘连接已关闭");
        Request current = request;
        for (int i = 0; i <= 4; i++) {
            Response response;
            try { response = client.newCall(current).execute(); }
            catch (IOException | RuntimeException e) { throw new IOException("无法连接网盘，请检查网络和证书"); }
            int code = response.code();
            if (code != 301 && code != 302 && code != 303 && code != 307 && code != 308)
                return response;
            String method = current.method();
            String location = response.header("Location");
            HttpUrl next = location == null ? null : current.url().resolve(location);
            response.close();
            boolean safeMethod = method.equals("GET") || method.equals("HEAD") || method.equals("PROPFIND");
            if (!safeMethod || next == null || !next.scheme().equals(base.scheme()) ||
                    !next.host().equals(base.host()) || next.port() != base.port() ||
                    !next.username().isEmpty() || !next.password().isEmpty() ||
                    next.query() != null || next.fragment() != null ||
                    !(next.encodedPath().startsWith(base.encodedPath()) ||
                      next.encodedPath().equals(base.encodedPath().substring(0, base.encodedPath().length()-1))))
                throw new IOException("网盘重定向超出授权目录或不支持该操作");
            for (String segment : next.pathSegments()) {
                if (segment.equals(".") || segment.equals("..") || segment.indexOf('/') >= 0 ||
                        segment.indexOf('\\') >= 0 || segment.matches("(?i).*%(?:25|2e|2f|5c).*"))
                    throw new IOException("网盘重定向包含不安全的路径");
            }
            current = current.newBuilder().url(next).build();
        }
        throw new IOException("网盘重定向次数过多");
    }

    private static IOException status(int code) {
        String reason;
        switch (code) {
            case 401: reason = "账号或密码无效"; break;
            case 403: reason = "没有访问权限"; break;
            case 404: reason = "文件或目录不存在"; break;
            case 405: reason = "网盘不支持此操作"; break;
            case 412: reason = "文件版本已变化或目标已存在"; break;
            case 416: reason = "网盘无法提供请求的文件范围"; break;
            case 507: reason = "网盘空间不足"; break;
            default: reason = "网盘返回错误";
        }
        return new IOException(reason + "（HTTP " + code + "）");
    }

    private static void success(Response r) throws IOException {
        if (!r.isSuccessful()) throw status(r.code());
    }

    private static void identity(Response r) throws IOException {
        String enc = r.header("Content-Encoding");
        if (enc != null && !enc.equalsIgnoreCase("identity"))
            throw new IOException("网盘返回了压缩内容，无法安全定位文件");
    }

    private static byte[] limited(ResponseBody body, int max) throws IOException {
        if (body == null) throw new IOException("网盘未返回内容");
        if (body.contentLength() > max) throw new IOException("文件超过允许的大小");
        try {
            InputStream in = body.byteStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(max, 8192));
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) != -1;) {
                if ((long)out.size() + n > max) throw new IOException("文件超过允许的大小");
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (IOException e) { throw new IOException("读取网盘内容失败或超过大小限制"); }
    }

    private Response propResponse(HttpUrl url) throws IOException {
        return execute(request(url).header("Depth", "0")
            .method("PROPFIND", RequestBody.create(XML, PROPS)).build());
    }

    private static final class Props {
        boolean collection, found;
        long size = -1;
        String etag, modified;
    }

    // Parse only successful property groups. DTDs and entity declarations are forbidden.
    private Props properties(HttpUrl url) throws IOException {
        byte[] data;
        try (Response r = propResponse(url)) {
            if (r.code() != 207) throw status(r.code());
            data = limited(r.body(), XML_LIMIT);
        }
        String xml = new String(data, StandardCharsets.UTF_8);
        if (xml.toUpperCase(Locale.US).contains("<!DOCTYPE") || xml.indexOf('\0') >= 0)
            throw new IOException("网盘属性格式不安全");
        final Props result = new Props();
        try {
            SAXParserFactory f = SAXParserFactory.newInstance();
            f.setNamespaceAware(true);
            f.newSAXParser().parse(new InputSource(new StringReader(xml)), new DefaultHandler() {
                boolean inGroup, collection;
                String tag = "", code, size, etag, modified;
                StringBuilder value = new StringBuilder();
                @Override public void startElement(String uri, String local, String q, Attributes a) {
                    String name = local.isEmpty() ? q : local;
                    if (name.equalsIgnoreCase("propstat")) {
                        inGroup = true; collection = false; code = size = etag = modified = null;
                    } else if (inGroup && name.equalsIgnoreCase("collection")) collection = true;
                    if (inGroup) { tag = name; value.setLength(0); }
                }
                @Override public void characters(char[] ch, int start, int len) {
                    if (inGroup && value.length() < 8192) value.append(ch, start, Math.min(len, 8192-value.length()));
                }
                @Override public void endElement(String uri, String local, String q) {
                    if (!inGroup) return;
                    String name = local.isEmpty() ? q : local, s = value.toString().trim();
                    if (name.equalsIgnoreCase("status")) code = s;
                    else if (name.equalsIgnoreCase("getcontentlength")) size = s;
                    else if (name.equalsIgnoreCase("getetag")) etag = s;
                    else if (name.equalsIgnoreCase("getlastmodified")) modified = s;
                    else if (name.equalsIgnoreCase("propstat")) {
                        if (code != null && code.matches("HTTP/\\S+\\s+2\\d\\d(?:\\s.*)?")) {
                            result.found = true; result.collection |= collection;
                            if (size != null) try { result.size = Long.parseLong(size); } catch (NumberFormatException ignored) {}
                            if (etag != null) result.etag = etag;
                            if (modified != null) result.modified = modified;
                        }
                        inGroup = false;
                    }
                }
            });
        } catch (Exception e) { throw new IOException("无法解析网盘属性"); }
        if (!result.found) throw new IOException("无法读取网盘资源属性");
        return result;
    }

    /** Checks access and, when writable, tests an actual nonzero range using a unique probe. */
    public String check() throws IOException {
        Props p = properties(base);
        if (!p.collection) throw new IOException("指定的网盘地址不是目录");
        String probe = ".yingjian-probe-" + UUID.randomUUID() + ".tmp";
        byte[] bytes = new byte[64];
        new java.security.SecureRandom().nextBytes(bytes);
        HttpUrl target = path(probe, false);
        try (Response r = execute(request(target).header("If-None-Match", "*")
                .put(RequestBody.create(MediaType.parse("application/octet-stream"), bytes)).build())) {
            if (!r.isSuccessful()) return "目录可读取，写入测试失败。" + status(r.code()).getMessage();
        }
        String message;
        try (Response r = execute(request(target).header("Range", "bytes=8-15").get().build())) {
            identity(r);
            if (r.code() == 206) {
                validateRange(r, 8, 15, bytes.length);
                byte[] got = limited(r.body(), 8);
                if (!Arrays.equals(got, Arrays.copyOfRange(bytes, 8, 16)))
                    throw new IOException("网盘返回的分段内容不正确");
                message = "目录可读写，支持分段播放和拖动。";
            } else if (r.code() == 200) {
                byte[] got = limited(r.body(), bytes.length);
                if (!Arrays.equals(got, bytes)) throw new IOException("网盘返回的测试内容不正确");
                message = "目录可读写，网盘不支持分段读取，播放需完整缓存。";
            } else throw status(r.code());
        } catch (IOException e) {
            message = "目录可写，分段测试失败。" + e.getMessage();
        }
        try (Response r = execute(request(target).delete().build())) {
            if (!r.isSuccessful()) message += " 测试文件清理失败，请在网盘中清理本次测试文件。";
        } catch (IOException e) { message += " 测试文件清理失败，请在网盘中清理本次测试文件。"; }
        return message;
    }

    public void mkdir(String rel) throws IOException {
        if (rel == null || rel.isEmpty()) throw new IOException("不能创建根目录");
        HttpUrl url = path(rel, true);
        try (Response r = execute(request(url).method("MKCOL", null).build())) {
            if (r.code() == 405) {
                if (!properties(url).collection) throw new IOException("目标已存在且不是目录");
            } else success(r);
        }
    }

    public void put(String rel, final InputStream input, final long size, String mime) throws IOException {
        if (rel == null || rel.isEmpty() || input == null || size < -1)
            throw new IOException("上传参数无效");
        final MediaType type = MediaType.parse(mime == null ? "application/octet-stream" : mime);
        if (type == null) throw new IOException("文件类型无效");
        RequestBody body = new RequestBody() {
            private final java.util.concurrent.atomic.AtomicBoolean used = new java.util.concurrent.atomic.AtomicBoolean();
            @Override public MediaType contentType() { return type; }
            @Override public long contentLength() { return size; }
            @Override public void writeTo(BufferedSink sink) throws IOException {
                if (!used.compareAndSet(false, true)) throw new IOException("请重新打开上传文件后重试");
                byte[] buf = new byte[65536]; long written = 0;
                while (size < 0 || written < size) {
                    int n = input.read(buf, 0, size < 0 ? buf.length : (int)Math.min(buf.length, size-written));
                    if (n < 0) {
                        if (size >= 0 && written != size) throw new IOException("上传文件长度不足");
                        break;
                    }
                    if (n == 0) continue;
                    sink.write(buf, 0, n); written += n;
                }
            }
        };
        try (Response r = execute(request(path(rel, false)).put(body).build())) { success(r); }
    }

    public byte[] get(String rel, int maxBytes) throws IOException {
        if (maxBytes < 0) throw new IOException("读取大小限制无效");
        try (Response r = execute(request(path(rel, false)).get().build())) {
            success(r); identity(r); return limited(r.body(), maxBytes);
        }
    }

    private static final class Meta {
        long size;
        String etag, modified;
    }

    private Meta metadata(String rel) throws IOException {
        HttpUrl url = path(rel, false);
        Meta m = new Meta();
        try (Response r = execute(request(url).head().build())) {
            if (r.code() != 405 && r.code() != 501) {
                success(r); identity(r);
                try { m.size = Long.parseLong(r.header("Content-Length", "-1")); }
                catch (NumberFormatException e) { m.size = -1; }
                m.etag = r.header("ETag"); m.modified = r.header("Last-Modified");
                if (m.size >= 0) return m;
            }
        }
        Props p = properties(url);
        if (p.size < 0 || p.collection) throw new IOException("网盘未提供有效的文件大小");
        m.size = p.size; m.etag = p.etag; m.modified = p.modified;
        return m;
    }

    public long size(String rel) throws IOException { return metadata(rel).size; }

    private static void validateRange(Response r, long start, long end, long total) throws IOException {
        String header = r.header("Content-Range", "");
        Matcher match = RANGE.matcher(header);
        try {
            if (!match.matches() || Long.parseLong(match.group(1)) != start ||
                    Long.parseLong(match.group(2)) != end || Long.parseLong(match.group(3)) != total)
                throw new IOException("网盘返回的文件范围不正确");
        } catch (NumberFormatException e) { throw new IOException("网盘返回的文件范围不正确"); }
    }

    public Reader open(String rel, File cacheDir, long maxCacheBytes) throws IOException {
        if (cacheDir == null || maxCacheBytes < 0) throw new IOException("缓存参数无效");
        Meta meta = metadata(rel);
        File dir = new File(cacheDir, "yingjian-dav-v1");
        synchronized (DISK_LOCK) {
            if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())
                throw new IOException("无法创建网盘缓存目录");
            prune(dir, maxCacheBytes, null);
        }
        String version = strong(meta.etag) ? meta.etag : UUID.randomUUID().toString();
        String key = hash(account + "\n" + path(rel, false).toString() + "\n" + version + "\n" + meta.size);
        return new Reader(rel, meta, dir, maxCacheBytes, key);
    }

    private static boolean strong(String etag) {
        return etag != null && etag.length() >= 2 && etag.startsWith("\"") && etag.endsWith("\"");
    }

    private static String hash(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder s = new StringBuilder(64);
            for (byte b : digest) s.append(String.format(Locale.US, "%02x", b & 255));
            return s.toString();
        } catch (Exception e) { throw new IllegalStateException("无法初始化缓存校验"); }
    }

    private static void prune(File dir, long budget, File keep) throws IOException {
        File[] files = dir.listFiles((d, n) -> n.matches("[0-9a-f]{64}(?:-[0-9]+|-)\\.dav"));
        if (files == null) throw new IOException("无法访问网盘缓存");
        Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        long total = 0;
        for (File f : files) total += f.length();
        for (File f : files) {
            if (total <= budget) break;
            if (f.equals(keep)) continue;
            long n = f.length();
            if (f.delete()) total -= n;
        }
        if (total > budget) throw new IOException("无法释放足够的网盘缓存空间");
    }

    private static byte[] readFile(File f, long offset, int count) throws IOException {
        byte[] out = new byte[count];
        try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
            in.seek(offset); in.readFully(out);
        }
        f.setLastModified(System.currentTimeMillis());
        return out;
    }

    /** Seekable, version-scoped reader. Reads are serialized per instance. */
    public final class Reader implements Closeable {
        private final String rel, key;
        private final Meta meta;
        private final File dir;
        private final long budget;
        private boolean ended;
        private long memoryStart = -1;
        private byte[] memory;

        private Reader(String rel, Meta meta, File dir, long budget, String key) {
            this.rel = rel; this.meta = meta; this.dir = dir; this.budget = budget; this.key = key;
        }

        public long size() { return meta.size; }

        public synchronized int readAt(long position, byte[] buffer, int offset, int length) throws IOException {
            if (ended || closed) throw new IOException("媒体读取器已关闭");
            if (buffer == null || offset < 0 || length < 0 || offset > buffer.length - length || position < 0)
                throw new IndexOutOfBoundsException("读取参数无效");
            if (length == 0) return 0;
            if (position >= meta.size) return -1;
            int wanted = (int)Math.min((long)length, meta.size-position), done = 0;
            int blockSize = budget > 0 ? (int)Math.min((long)BLOCK, budget) : BLOCK;
            while (done < wanted) {
                long pos = position + done, start = (pos / blockSize) * blockSize;
                if (start != memoryStart) {
                    memory = block(start, (int)Math.min((long)blockSize, meta.size-start));
                    memoryStart = start;
                }
                int from = (int)(pos-start), n = Math.min(wanted-done, memory.length-from);
                System.arraycopy(memory, from, buffer, offset+done, n); done += n;
            }
            return done;
        }

        private File blockFile(long start, int blockSize) {
            return new File(dir, key + "-" + (start / blockSize) + ".dav");
        }

        private byte[] block(long start, int count) throws IOException {
            // The block size is part of the name so changing budgets cannot mix layouts.
            int blockSize = budget > 0 ? (int)Math.min((long)BLOCK, budget) : BLOCK;
            File block = new File(dir, hash(key + ":" + blockSize) + "-" + (start / blockSize) + ".dav");
            File full = new File(dir, key + "-.dav");
            synchronized (DISK_LOCK) {
                if (full.isFile() && full.length() == meta.size) return readFile(full, start, count);
                if (block.isFile() && block.length() == count) return readFile(block, 0, count);
            }
            Request.Builder req = request(path(rel, false)).header("Range", "bytes=" + start + "-" + (start+count-1));
            if (strong(meta.etag)) req.header("If-Match", meta.etag);
            else if (meta.modified != null && !meta.modified.isEmpty()) req.header("If-Unmodified-Since", meta.modified);
            try (Response r = execute(req.get().build())) {
                identity(r);
                String actual = r.header("ETag");
                if (strong(meta.etag) && actual != null && !meta.etag.equals(actual))
                    throw new IOException("文件版本已变化，请重新打开");
                String modified = r.header("Last-Modified");
                if (!strong(meta.etag) && meta.modified != null && modified != null && !meta.modified.equals(modified))
                    throw new IOException("文件版本已变化，请重新打开");
                if (r.code() == 206) {
                    validateRange(r, start, start+count-1, meta.size);
                    byte[] data = limited(r.body(), count);
                    if (data.length != count) throw new IOException("网盘返回的分段长度不正确");
                    if (budget >= count) synchronized (DISK_LOCK) {
                        writeBlock(block, data, budget);
                    }
                    return data;
                }
                if (r.code() == 200) {
                    if (meta.size > budget) throw new IOException("网盘不支持分段读取，完整文件超过缓存预算");
                    return fullFallback(r.body(), full, start, count);
                }
                throw status(r.code());
            }
        }

        private byte[] fullFallback(ResponseBody body, File full, long start, int count) throws IOException {
            if (body == null || (body.contentLength() >= 0 && body.contentLength() != meta.size))
                throw new IOException("网盘返回的文件长度不正确");
            File temp = File.createTempFile("download-", ".tmp", dir);
            try {
                long total = 0;
                try (OutputStream out = new FileOutputStream(temp)) {
                    InputStream in = body.byteStream(); byte[] buf = new byte[65536];
                    for (int n; (n = in.read(buf)) != -1;) {
                        if (n > meta.size-total) throw new IOException("网盘返回的文件长度不正确");
                        out.write(buf, 0, n); total += n;
                    }
                } catch (IOException e) { throw new IOException("完整文件缓存失败或长度不正确"); }
                if (total != meta.size) throw new IOException("网盘返回的文件长度不正确");
                synchronized (DISK_LOCK) {
                    if (full.exists()) full.delete();
                    if (!temp.renameTo(full)) throw new IOException("无法保存完整文件缓存");
                    prune(dir, budget, full);
                    return readFile(full, start, count);
                }
            } finally { if (temp.exists()) temp.delete(); }
        }

        @Override public synchronized void close() { ended = true; memory = null; memoryStart = -1; }
    }

    private static void writeBlock(File target, byte[] data, long budget) throws IOException {
        File temp = File.createTempFile("block-", ".tmp", target.getParentFile());
        try {
            try (OutputStream out = new FileOutputStream(temp)) { out.write(data); }
            if (target.exists()) target.delete();
            if (!temp.renameTo(target)) throw new IOException("无法保存网盘缓存");
            prune(target.getParentFile(), budget, target);
        } finally { if (temp.exists()) temp.delete(); }
    }

    @Override public void close() {
        closed = true;
        client.dispatcher().cancelAll();
        client.dispatcher().executorService().shutdown();
        client.connectionPool().evictAll();
    }
}
