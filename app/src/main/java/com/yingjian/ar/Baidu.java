package com.yingjian.ar;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;
import okhttp3.*;
import okio.BufferedSink;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Scoped Baidu Netdisk storage. All network operations must run off the main thread. */
public final class Baidu implements Closeable {
    private static final String API = "https://pan.baidu.com", PCS = "https://d.pcs.baidu.com";
    private static final String FILE = "/rest/2.0/xpan/file", NAS = "/rest/2.0/xpan/nas",
            META = "/rest/2.0/xpan/multimedia", SLICE = "/rest/2.0/pcs/superfile2";
    private static final int CHUNK = 4 * 1024 * 1024, MAX_PARTS = 1024, JSON_LIMIT = 8 * 1024 * 1024;
    private static final Object CACHE_LOCK = new Object();
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(20, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(90, TimeUnit.SECONDS).build();
    private final String token, root, api, pcs;
    private final File scratch;
    private final boolean localTest;
    private volatile boolean closed;

    public Baidu(String accessToken, String authorizedRoot, File scratchDir) throws IOException {
        this(accessToken, authorizedRoot, scratchDir, API, PCS, false);
    }

    // Test endpoints are constrained to loopback and are never used by the public constructor.
    Baidu(String accessToken, String authorizedRoot, File scratchDir, String api, String pcs) throws IOException {
        this(accessToken, authorizedRoot, scratchDir, api, pcs, true);
    }

    private Baidu(String t, String r, File s, String a, String p, boolean test) throws IOException {
        if (t == null || t.trim().isEmpty() || t.indexOf('\r') >= 0 || t.indexOf('\n') >= 0)
            throw new IOException("请先连接百度网盘");
        if (r == null || !r.startsWith("/") || r.length() < 2 || r.endsWith("/"))
            throw new IOException("百度网盘授权目录无效");
        validateRelative(r.substring(1), false);
        if (s == null) throw new IOException("临时目录无效");
        if (test && (!loopback(a) || !loopback(p))) throw new IOException("测试地址无效");
        token=t; root=r; scratch=s; api=a; pcs=p; localTest=test;
    }

    private static boolean loopback(String s) {
        HttpUrl u=HttpUrl.parse(s);
        return u != null && u.scheme().equals("http") && u.host().equals("127.0.0.1")
                && u.username().isEmpty() && u.password().isEmpty() && u.encodedPath().equals("/")
                && u.query()==null && u.fragment()==null;
    }
    private static void validateRelative(String rel, boolean allowEmpty) throws IOException {
        if (rel == null || (!allowEmpty && rel.isEmpty()) || rel.startsWith("/") || rel.endsWith("/"))
            throw new IOException("百度网盘路径无效");
        if (rel.isEmpty()) return;
        for (String part : rel.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..") ||
                    part.matches("(?i).*(%2e|%2f|%5c).*"))
                throw new IOException("百度网盘路径包含不安全的片段");
            for (int i=0;i<part.length();i++)
                if (Character.isISOControl(part.charAt(i)) || "\\:*?\"<>|".indexOf(part.charAt(i))>=0)
                    throw new IOException("百度网盘路径无效");
        }
    }
    private String absolute(String rel, boolean allowEmpty) throws IOException {
        validateRelative(rel, allowEmpty);
        return rel.isEmpty() ? root : root + "/" + rel;
    }
    private static IOException network() { return new IOException("无法连接百度网盘，请检查网络"); }
    private static IOException status(int code) {
        if (code == 401 || code == 403) return new IOException("百度网盘授权不足或已过期，请重新登录");
        return new IOException("百度网盘返回错误（HTTP " + code + "）");
    }
    private static Response call(Request req) throws IOException {
        try { return HTTP.newCall(req).execute(); }
        catch (IOException | RuntimeException e) { throw network(); }
    }
    private HttpUrl.Builder url(String base, String path) throws IOException {
        if (closed) throw new IOException("百度网盘连接已关闭");
        HttpUrl u=HttpUrl.parse(base + path);
        if (u==null) throw network();
        return u.newBuilder().addQueryParameter("access_token", token);
    }
    private static byte[] bounded(Response r, int max) throws IOException {
        if (max < 0 || r.body()==null || r.body().contentLength()>max)
            throw new IOException("文件超过大小限制");
        try {
            ByteArrayOutputStream out=new ByteArrayOutputStream(Math.min(max, 8192));
            InputStream in=r.body().byteStream(); byte[] b=new byte[8192];
            for (int n; (n=in.read(b))!=-1;) {
                if ((long)out.size()+n>max) throw new IOException("limit");
                out.write(b,0,n);
            }
            return out.toByteArray();
        } catch (IOException e) { throw new IOException("读取百度网盘文件失败或超过大小限制"); }
    }
    private static JSONObject json(Request req) throws IOException {
        return json(req,false);
    }
    private static IOException apiError(int code) {
        if (code==-6 || code==111) return new IOException("百度网盘授权已过期，请重新连接（错误码 " + code + "）");
        return new IOException("百度网盘操作失败（错误码 " + code + "）");
    }
    private static JSONObject json(Request req,boolean slice) throws IOException {
        try (Response r=call(req)) {
            if (!r.isSuccessful()) throw status(r.code());
            try {
                JSONObject obj=new JSONObject(new String(bounded(r, JSON_LIMIT), StandardCharsets.UTF_8));
                if (obj.has("error_code")) throw apiError(obj.optInt("error_code",-1));
                if (!obj.has("errno") && !(slice && obj.optString("md5","").matches("(?i)[0-9a-f]{32}")))
                    throw new IOException("百度网盘响应无效");
                int code=obj.has("errno")?obj.getInt("errno"):0;
                if (code!=0) throw apiError(code);
                return obj;
            } catch (JSONException e) { throw new IOException("百度网盘响应格式无效"); }
        }
    }
    private JSONObject getJson(String path, String... args) throws IOException {
        HttpUrl.Builder u=url(api,path);
        for (int i=0;i<args.length;i+=2) u.addQueryParameter(args[i],args[i+1]);
        return json(new Request.Builder().url(u.build()).get().build());
    }
    private JSONObject post(String method, String... args) throws IOException {
        HttpUrl u=url(api,FILE).addQueryParameter("method",method).build();
        FormBody.Builder b=new FormBody.Builder();
        for (int i=0;i<args.length;i+=2) b.add(args[i],args[i+1]);
        return json(new Request.Builder().url(u).post(b.build()).build());
    }
    public static String account(String token) throws IOException {
        Baidu b=new Baidu(token, "/unused", new File("."));
        return b.accountInfo();
    }
    private String accountInfo() throws IOException {
        JSONObject j=getJson(NAS,"method","uinfo");
        long uk=j.optLong("uk",0);
        if (uk<=0) throw new IOException("无法识别百度网盘账号");
        return Long.toString(uk);
    }
    static String account(String token, String api, String pcs) throws IOException {
        return new Baidu(token, "/unused", new File("."), api, pcs).accountInfo();
    }

    private static final class Entry {
        final String name, path, md5; final long id, size, mtime; final boolean dir;
        Entry(JSONObject j) throws IOException {
            name=j.optString("server_filename","");
            path=j.optString("path",""); md5=j.optString("md5","");
            id=j.optLong("fs_id",0); size=j.optLong("size",-1);
            mtime=j.optLong("server_mtime",0); dir=j.optInt("isdir",-1)==1;
            validateRelative(name,false);
            if (name.indexOf('/')>=0) throw new IOException("百度网盘文件名无效");
        }
    }
    private List<Entry> list(String rel) throws IOException {
        String dir=absolute(rel,true);
        List<Entry> result=new ArrayList<>();
        Set<String> seen=new HashSet<>();
        for (int start=0;start<100000;) {
            JSONObject j=getJson(FILE,"method","list","dir",dir,"order","name","desc","0",
                    "start",Integer.toString(start),"limit","1000");
            JSONArray a=j.optJSONArray("list");
            if (a==null) throw new IOException("百度网盘目录响应无效");
            for (int i=0;i<a.length();i++) {
                JSONObject o=a.optJSONObject(i);
                if (o==null) throw new IOException("百度网盘目录响应无效");
                Entry e=new Entry(o);
                if (!e.path.equals(dir+"/"+e.name) || !seen.add(e.name))
                    throw new IOException("百度网盘目录响应无效");
                result.add(e);
            }
            if (a.length()<1000) return result;
            start+=a.length();
        }
        throw new IOException("百度网盘目录项目过多");
    }
    public void check() throws IOException { list(""); }
    public List<String> entries(String relativeDirectory) throws IOException {
        List<String> out=new ArrayList<>();
        for (Entry e:list(relativeDirectory)) out.add(e.name+(e.dir?"/":""));
        return out;
    }
    private Entry find(String rel) throws IOException {
        absolute(rel,false);
        int slash=rel.lastIndexOf('/');
        String parent=slash<0?"":rel.substring(0,slash), name=rel.substring(slash+1);
        for (Entry e:list(parent)) if (e.name.equals(name)) return e;
        throw new IOException("百度网盘文件或目录不存在");
    }
    public long size(String rel) throws IOException {
        Entry e=find(rel);
        if (e.dir || e.size<0) throw new IOException("百度网盘文件大小无效");
        return e.size;
    }
    public void mkdir(String rel) throws IOException {
        absolute(rel,false);
        String current="";
        for (String part:rel.split("/")) {
            current=current.isEmpty()?part:current+"/"+part;
            boolean exists=false;
            for (Entry e:list(current.indexOf('/')<0?"":current.substring(0,current.lastIndexOf('/')))) {
                if (e.name.equals(part)) {
                    if (!e.dir) throw new IOException("百度网盘目标已存在且不是目录");
                    exists=true; break;
                }
            }
            if (!exists) {
                try { post("create","path",absolute(current,false),"isdir","1","rtype","0"); }
                catch (IOException e) {
                    // A concurrent creator may have won the race.
                    Entry actual=find(current);
                    if (!actual.dir) throw e;
                }
            }
        }
    }

    private static String digest(String algorithm, byte[] data, int length) throws IOException {
        try {
            MessageDigest d=MessageDigest.getInstance(algorithm);
            d.update(data,0,length);
            return hex(d.digest());
        } catch (Exception e) { throw new IOException("无法计算文件校验值"); }
    }
    private static String hex(byte[] bytes) {
        char[] chars=new char[bytes.length*2], digits="0123456789abcdef".toCharArray();
        for (int i=0;i<bytes.length;i++) {
            chars[2*i]=digits[(bytes[i]>>4)&15]; chars[2*i+1]=digits[bytes[i]&15];
        }
        return new String(chars);
    }
    private static void directory(File dir) throws IOException {
        if (dir==null || (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()))
            throw new IOException("无法创建临时目录");
    }
    private static int fill(InputStream in, byte[] block) throws IOException {
        int count=0;
        try {
            while (count<block.length) {
                int n=in.read(block,count,block.length-count);
                if (n<0) break;
                if (n==0) { int b=in.read(); if (b<0) break; block[count++]=(byte)b; }
                else count+=n;
            }
            return count;
        } catch (IOException e) { throw new IOException("读取待上传文件失败"); }
    }
    /** Spools at most 4 GiB, using one temporary file and 4 MiB parts. Does not close the input. */
    public void put(String rel, InputStream stream, long byteCount, String mime) throws IOException {
        String path=absolute(rel,false);
        if (stream==null || byteCount < -1 || byteCount > (long)CHUNK*MAX_PARTS)
            throw new IOException("上传大小无效或超过限制");
        directory(scratch);
        File temp=File.createTempFile("yingjian-baidu-", ".part", scratch);
        try {
            List<String> hashes=new ArrayList<>();
            long total=0;
            byte[] block=new byte[CHUNK];
            try (OutputStream out=new FileOutputStream(temp)) {
                while (true) {
                    int n=fill(stream,block);
                    if (n==0 && !hashes.isEmpty()) break;
                    if (hashes.size()>=MAX_PARTS || total+n>(long)CHUNK*MAX_PARTS ||
                            (byteCount>=0 && total+n>byteCount))
                        throw new IOException("上传文件超过大小限制");
                    out.write(block,0,n);
                    hashes.add(digest("MD5",block,n)); total+=n;
                    if (n<CHUNK) break;
                }
            }
            if (byteCount>=0 && byteCount!=total) throw new IOException("上传文件大小与声明不一致");
            String list=new JSONArray(hashes).toString();
            JSONObject pre=post("precreate","path",path,"size",Long.toString(total),"isdir","0",
                    "autoinit","1","rtype","2","block_list",list);
            int type=pre.optInt("return_type",1);
            String upload=pre.optString("uploadid","");
            if (type==2 && upload.isEmpty()) {
                Entry e=find(rel);
                if (e.dir || e.size!=total) throw new IOException("百度网盘秒传结果无效");
                return;
            }
            if (upload.isEmpty()) throw new IOException("百度网盘未返回上传标识");
            JSONArray needed=pre.optJSONArray("block_list");
            if (needed==null) throw new IOException("百度网盘未返回分片列表");
            Set<Integer> sent=new HashSet<>();
            for (int i=0;i<needed.length();i++) {
                int seq=needed.optInt(i,-1);
                if (seq<0 || seq>=hashes.size() || !sent.add(seq))
                    throw new IOException("百度网盘分片列表无效");
                long offset=(long)seq*CHUNK, length=Math.min(CHUNK,total-offset);
                HttpUrl u=url(pcs,SLICE).addQueryParameter("method","upload")
                        .addQueryParameter("type","tmpfile").addQueryParameter("path",path)
                        .addQueryParameter("uploadid",upload).addQueryParameter("partseq",Integer.toString(seq)).build();
                RequestBody part=new SliceBody(temp,offset,length,mime);
                MultipartBody body=new MultipartBody.Builder().setType(MultipartBody.FORM)
                        .addFormDataPart("file","file",part).build();
                JSONObject response=json(new Request.Builder().url(u).post(body).build(),true);
                if (!hashes.get(seq).equalsIgnoreCase(response.optString("md5","")))
                    throw new IOException("百度网盘分片校验失败");
            }
            JSONObject created=post("create","path",path,"size",Long.toString(total),"isdir","0",
                    "rtype","2","uploadid",upload,"block_list",list);
            if (!path.equals(created.optString("path","")) || created.optLong("size",-1)!=total)
                throw new IOException("百度网盘上传结果大小或路径不匹配");
        } finally { temp.delete(); }
    }
    private static final class SliceBody extends RequestBody {
        private final File file; private final long offset, length; private final MediaType type;
        SliceBody(File f,long o,long n,String mime) {
            file=f; offset=o; length=n;
            MediaType parsed=mime==null?null:MediaType.parse(mime);
            type=parsed==null?MediaType.parse("application/octet-stream"):parsed;
        }
        @Override public MediaType contentType() { return type; }
        @Override public long contentLength() { return length; }
        @Override public void writeTo(BufferedSink sink) throws IOException {
            try (RandomAccessFile in=new RandomAccessFile(file,"r")) {
                in.seek(offset); byte[] b=new byte[65536]; long remaining=length;
                while (remaining>0) {
                    int n=in.read(b,0,(int)Math.min(b.length,remaining));
                    if (n<0) throw new EOFException();
                    sink.write(b,0,n); remaining-=n;
                }
            }
        }
    }
    private HttpUrl downloadUrl(Entry e) throws IOException {
        if (e.dir || e.id<=0 || e.size<0) throw new IOException("百度网盘文件信息无效");
        JSONObject j=getJson(META,"method","filemetas","dlink","1","fsids","["+e.id+"]");
        JSONArray a=j.optJSONArray("list");
        JSONObject meta=a==null || a.length()!=1?null:a.optJSONObject(0);
        if (meta==null || meta.optLong("fs_id",-1)!=e.id || !e.path.equals(meta.optString("path",""))
                || meta.optLong("size",-1)!=e.size || meta.optInt("isdir",-1)!=0)
            throw new IOException("百度网盘文件版本已变化");
        HttpUrl u=HttpUrl.parse(meta.optString("dlink",""));
        if (!trusted(u)) throw new IOException("百度网盘下载地址无效");
        return u.newBuilder().removeAllQueryParameters("access_token")
                .addQueryParameter("access_token",token).build();
    }
    private boolean trusted(HttpUrl u) {
        if (u==null || !u.username().isEmpty() || !u.password().isEmpty() || u.fragment()!=null) return false;
        if (localTest) {
            HttpUrl a=HttpUrl.parse(api), p=HttpUrl.parse(pcs);
            return u.scheme().equals("http") && u.host().equals("127.0.0.1")
                    && (u.port()==a.port() || u.port()==p.port());
        }
        String host=u.host();
        return u.isHttps() && u.port()==443 && (host.equals("baidu.com") || host.endsWith(".baidu.com")
                || host.equals("baidupcs.com") || host.endsWith(".baidupcs.com"));
    }
    private Response download(Entry e) throws IOException {
        return download(downloadUrl(e),-1,-1,null);
    }
    private Response download(HttpUrl address,long start,long end,String ifMatch) throws IOException {
        HttpUrl u=address;
        for (int i=0;i<5;i++) {
            if (closed) throw new IOException("百度网盘连接已关闭");
            Request.Builder req=new Request.Builder().url(u).header("User-Agent","pan.baidu.com")
                    .header("Accept-Encoding","identity");
            if (start>=0) req.header("Range","bytes="+start+"-"+end);
            if (ifMatch!=null) req.header("If-Match",ifMatch);
            Response r=call(req.get().build());
            int code=r.code();
            if (code!=301 && code!=302 && code!=303 && code!=307 && code!=308) return r;
            String location=r.header("Location");
            HttpUrl next=location==null?null:u.resolve(location);
            r.close();
            if (!trusted(next)) throw new IOException("百度网盘下载重定向无效");
            u=next;
        }
        throw new IOException("百度网盘下载重定向次数过多");
    }
    private static void validateDownload(Response r,long size) throws IOException {
        if (r.code()!=200) throw status(r.code());
        String encoding=r.header("Content-Encoding");
        if (encoding!=null && !encoding.equalsIgnoreCase("identity"))
            throw new IOException("百度网盘下载编码无效");
        if (r.body()==null || (r.body().contentLength()>=0 && r.body().contentLength()!=size))
            throw new IOException("百度网盘文件大小已变化");
    }
    public byte[] get(String rel,int max) throws IOException {
        if (max<0) throw new IOException("读取大小限制无效");
        Entry e=find(rel);
        if (e.dir || e.size<0 || e.size>max) throw new IOException("百度网盘文件超过大小限制");
        try (Response r=download(e)) {
            validateDownload(r,e.size);
            byte[] bytes=bounded(r,max);
            if (bytes.length!=e.size) throw new IOException("百度网盘文件大小已变化");
            return bytes;
        }
    }
    private String cacheKey(Entry e) throws IOException {
        byte[] b=(token+"\n"+e.path+"\n"+e.id+"\n"+e.size+"\n"+e.mtime+"\n"+e.md5)
                .getBytes(StandardCharsets.UTF_8);
        // A missing version marker must never cause reuse of stale data.
        if (e.mtime<=0 && e.md5.isEmpty()) return UUID.randomUUID().toString().replace("-","");
        return digest("SHA-256",b,b.length);
    }
    private static void prune(File dir,long budget,File keep) throws IOException {
        File[] files=dir.listFiles((d,n)->n.matches("[0-9a-f]{32,64}\\.cache"));
        if (files==null) throw new IOException("无法访问百度网盘缓存");
        Arrays.sort(files,(a,b)->Long.compare(a.lastModified(),b.lastModified()));
        long total=0;
        for (File f:files) {
            if (!f.getCanonicalFile().getParentFile().equals(dir.getCanonicalFile()))
                throw new IOException("百度网盘缓存目录无效");
            total+=f.length();
        }
        for (File f:files) {
            if (total<=budget) break;
            if (f.equals(keep)) continue;
            long n=f.length(); if (f.delete()) total-=n;
        }
        if (total>budget) throw new IOException("无法释放足够的百度网盘缓存空间");
    }
    /** Returns a complete local file. maxBytes bounds both the individual file and the LRU cache. */
    public File fetch(String rel,File cacheDir,long maxBytes) throws IOException {
        if (cacheDir==null || maxBytes<0) throw new IOException("缓存参数无效");
        Entry e=find(rel);
        return fetchEntry(e,cacheDir,maxBytes,null);
    }
    private File fetchEntry(Entry e,File cacheDir,long maxBytes,Response supplied) throws IOException {
        if (e.dir || e.size<0 || e.size>maxBytes) throw new IOException("百度网盘文件超过缓存预算");
        String key=cacheKey(e);
        File dir=new File(cacheDir,"yingjian-baidu-v1"), target=new File(dir,key+".cache");
        synchronized (CACHE_LOCK) {
            directory(dir);
            if (!dir.getCanonicalFile().getParentFile().equals(cacheDir.getCanonicalFile()))
                throw new IOException("百度网盘缓存目录无效");
            prune(dir,maxBytes,target);
            if (!target.isFile() || target.length()!=e.size) {
                if (target.exists() && !target.delete()) throw new IOException("无法清理百度网盘缓存");
                prune(dir,maxBytes-e.size,null);
                File temp=File.createTempFile("baidu-", ".tmp",dir);
                try {
                    try (Response r=supplied==null?download(e):supplied) {
                        validateDownload(r,e.size);
                        try (OutputStream out=new FileOutputStream(temp)) {
                            InputStream in=r.body().byteStream(); byte[] b=new byte[65536]; long nread=0;
                            for (int n;(n=in.read(b))!=-1;) {
                                if (n>e.size-nread) throw new IOException();
                                out.write(b,0,n); nread+=n;
                            }
                            if (nread!=e.size) throw new IOException();
                        } catch (IOException ex) { throw new IOException("下载百度网盘文件失败或文件大小已变化"); }
                    }
                    if (!temp.renameTo(target)) throw new IOException("无法保存百度网盘缓存");
                } finally { temp.delete(); }
            }
            target.setLastModified(System.currentTimeMillis());
            return target;
        }
    }
    private static final int READ_BLOCK=1024*1024;
    private static boolean sameVersion(Entry a,Entry b) {
        return !a.dir && !b.dir && a.id==b.id && a.size==b.size && a.mtime==b.mtime
                && a.md5.equals(b.md5) && a.path.equals(b.path);
    }
    private void verifyVersion(String rel,Entry expected) throws IOException {
        if (!sameVersion(expected,find(rel))) throw new IOException("百度网盘文件版本已变化，请重新打开");
    }
    /** Opens a seekable reader. Range-capable servers need no disk cache. */
    public Reader open(String rel,File cacheDir,long budget) throws IOException {
        if (cacheDir==null || budget<0) throw new IOException("缓存参数无效");
        Entry e=find(rel);
        if (e.dir || e.size<0 || e.id<=0) throw new IOException("百度网盘文件信息无效");
        Reader reader=new Reader(rel,e,cacheDir,budget);
        if (e.mtime<=0 && e.md5.isEmpty()) reader.fullFile(null);
        else if (e.size>0) reader.address=downloadUrl(e);
        return reader;
    }
    public final class Reader implements Closeable {
        private final String rel;
        private final Entry entry;
        private final File cacheDir;
        private final long budget;
        private final LinkedHashMap<Long,byte[]> blocks=new LinkedHashMap<Long,byte[]>(4,0.75f,true) {
            @Override protected boolean removeEldestEntry(Map.Entry<Long,byte[]> e) { return size()>3; }
        };
        private HttpUrl address;
        private RandomAccessFile local;
        private String etag;
        private boolean ended;
        private Reader(String r,Entry e,File c,long b) { rel=r; entry=e; cacheDir=c; budget=b; }
        public long size() { return entry.size; }
        private void fullFile(Response response) throws IOException {
            if (entry.size>budget) throw new IOException("百度网盘文件超过完整缓存预算");
            File f=fetchEntry(entry,cacheDir,budget,response);
            if (entry.mtime>0 || !entry.md5.isEmpty()) {
                try { verifyVersion(rel,entry); }
                catch (IOException ex) { f.delete(); throw ex; }
            }
            local=new RandomAccessFile(f,"r");
            blocks.clear();
        }
        private byte[] block(long index) throws IOException {
            byte[] cached=blocks.get(index);
            if (cached!=null) return cached;
            long start=index*READ_BLOCK, end=start+Math.min((long)READ_BLOCK,entry.size-start)-1;
            for (int attempt=0;attempt<2;attempt++) {
                try (Response r=download(address,start,end,etag)) {
                    int code=r.code();
                    if ((code==401 || code==403 || code==404 || code==410) && attempt==0) {
                        verifyVersion(rel,entry);
                        address=downloadUrl(entry);
                        continue;
                    }
                    if (code==200) {
                        if (etag!=null && !etag.equals(r.header("ETag")))
                            throw new IOException("百度网盘文件版本已变化，请重新打开");
                        fullFile(r);
                        return null;
                    }
                    if (code==412) throw new IOException("百度网盘文件版本已变化，请重新打开");
                    if (code!=206) throw status(code);
                    String encoding=r.header("Content-Encoding");
                    if (encoding!=null && !encoding.equalsIgnoreCase("identity"))
                        throw new IOException("百度网盘下载编码无效");
                    String expected="bytes "+start+"-"+end+"/"+entry.size;
                    if (!expected.equalsIgnoreCase(r.header("Content-Range","")) || r.body()==null)
                        throw new IOException("百度网盘分段范围无效");
                    int length=(int)(end-start+1);
                    byte[] data=bounded(r,length);
                    if (data.length!=length) throw new IOException("百度网盘分段大小无效");
                    String tag=r.header("ETag");
                    if (etag!=null && !etag.equals(tag)) throw new IOException("百度网盘文件版本已变化，请重新打开");
                    // Only a strong ETag can safely identify byte-for-byte content across requests.
                    if (etag==null) {
                        verifyVersion(rel,entry);
                        if (tag!=null && tag.length()>=2 && tag.startsWith("\"") && tag.endsWith("\""))
                            etag=tag;
                        else if (!entry.md5.matches("(?i)[0-9a-f]{32}")) {
                            // A second-resolution timestamp alone cannot distinguish rapid overwrites.
                            fullFile(null);
                            return null;
                        }
                    }
                    blocks.put(index,data);
                    return data;
                }
            }
            throw new IOException("百度网盘下载地址已失效，请重新打开");
        }
        public synchronized int readAt(long pos,byte[] buf,int off,int len) throws IOException {
            if (ended || closed) throw new IOException("百度网盘读取器已关闭");
            if (buf==null || pos<0 || off<0 || len<0 || off>buf.length-len)
                throw new IndexOutOfBoundsException();
            if (len==0) return 0;
            if (pos>=entry.size) return -1;
            int count=(int)Math.min((long)len,entry.size-pos), done=0;
            while (done<count) {
                if (local!=null) {
                    local.seek(pos+done);
                    int n=local.read(buf,off+done,count-done);
                    if (n<=0) throw new IOException("百度网盘缓存读取失败");
                    done+=n;
                } else {
                    long at=pos+done;
                    byte[] data=block(at/READ_BLOCK);
                    if (data==null) continue;
                    int offset=(int)(at%READ_BLOCK), n=Math.min(count-done,data.length-offset);
                    System.arraycopy(data,offset,buf,off+done,n); done+=n;
                }
            }
            return done;
        }
        @Override public synchronized void close() throws IOException {
            if (!ended) {
                ended=true; blocks.clear(); address=null;
                if (local!=null) { local.close(); local=null; }
            }
        }
    }
    @Override public void close() { closed=true; }
}
