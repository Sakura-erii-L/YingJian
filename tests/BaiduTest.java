package com.yingjian.ar;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpExchange;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/** Offline loopback contract tests. Run with okhttp, okio and org.json on the classpath. */
public final class BaiduTest {
    private static final String ROOT="/映笺", TOKEN="offline-test-token";
    private final Map<String,byte[]> files=new TreeMap<>();
    private final Set<String> dirs=new TreeSet<>();
    private final AtomicReference<Throwable> failure=new AtomicReference<>();
    private final Map<Integer,byte[]> parts=new HashMap<>();
    private String pending, origin;
    private long pendingSize;
    private int downloads, uploads, creates, version=1;
    private int rangeRequests, metaRequests;
    private volatile boolean badRedirect, badSlice, shortDownload, ignoreRange, badRange, expired, noVersion, changeRange, sliceNoErrno, sliceError, noEtag, differentEtag;
    private HttpServer server;

    private static byte[] read(InputStream in) throws IOException {
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        byte[] b=new byte[65536]; for (int n;(n=in.read(b))!=-1;) out.write(b,0,n);
        return out.toByteArray();
    }
    private static Map<String,String> params(String s) throws Exception {
        Map<String,String> m=new HashMap<>();
        if (s==null || s.isEmpty()) return m;
        for (String pair:s.split("&")) {
            String[] kv=pair.split("=",2);
            m.put(URLDecoder.decode(kv[0],"UTF-8"), URLDecoder.decode(kv.length>1?kv[1]:"","UTF-8"));
        }
        return m;
    }
    private static String md5(byte[] b) throws Exception {
        StringBuilder s=new StringBuilder();
        for (byte x:MessageDigest.getInstance("MD5").digest(b)) s.append(String.format("%02x",x&255));
        return s.toString();
    }
    private static void reply(HttpExchange x, int status, byte[] b) throws IOException {
        x.sendResponseHeaders(status,b.length==0?-1:b.length);
        if (b.length>0) x.getResponseBody().write(b);
        x.close();
    }
    private static void json(HttpExchange x, JSONObject j) throws IOException {
        reply(x,200,j.toString().getBytes(StandardCharsets.UTF_8));
    }
    private static JSONObject ok() throws Exception { return new JSONObject().put("errno",0); }
    private void handle(HttpExchange x) throws Exception {
        Map<String,String> q=params(x.getRequestURI().getRawQuery());
        String path=x.getRequestURI().getPath();
        if (!TOKEN.equals(q.get("access_token"))) throw new AssertionError("missing token");
        if (path.equals("/rest/2.0/xpan/nas")) {
            if (!"uinfo".equals(q.get("method"))) throw new AssertionError();
            json(x,ok().put("uk",123456789012345L)); return;
        }
        if (path.equals("/rest/2.0/xpan/file")) {
            String method=q.get("method");
            if (method.equals("list")) {
                String dir=q.get("dir"); JSONArray a=new JSONArray();
                if (!dirs.contains(dir)) { json(x,new JSONObject().put("errno",-9)); return; }
                for (String p:dirs) if (parent(p).equals(dir)) a.put(entry(p,true));
                for (String p:files.keySet()) if (parent(p).equals(dir)) a.put(entry(p,false));
                json(x,ok().put("list",a)); return;
            }
            Map<String,String> form=params(new String(read(x.getRequestBody()),StandardCharsets.UTF_8));
            String p=form.get("path");
            if (!p.startsWith(ROOT+"/")) throw new AssertionError("scope");
            if (method.equals("precreate")) {
                pending=p; pendingSize=Long.parseLong(form.get("size")); parts.clear();
                JSONArray hashes=new JSONArray(form.get("block_list")), needed=new JSONArray();
                for (int i=0;i<hashes.length();i++) needed.put(i);
                json(x,ok().put("uploadid","fake-upload").put("return_type",1).put("block_list",needed)); return;
            }
            if (method.equals("create")) {
                creates++;
                if ("1".equals(form.get("isdir"))) {
                    dirs.add(p); json(x,ok().put("path",p)); return;
                }
                if (!p.equals(pending) || !"fake-upload".equals(form.get("uploadid"))) throw new AssertionError();
                JSONArray hashes=new JSONArray(form.get("block_list"));
                ByteArrayOutputStream out=new ByteArrayOutputStream();
                for (int i=0;i<hashes.length();i++) {
                    byte[] b=parts.get(i);
                    if (b==null || !hashes.getString(i).equals(md5(b))) throw new AssertionError("chunk mismatch");
                    out.write(b);
                }
                byte[] b=out.toByteArray();
                if (b.length!=pendingSize) throw new AssertionError("size");
                files.put(p,b); version++;
                json(x,ok().put("path",p).put("size",b.length)); return;
            }
        }
        if (path.equals("/rest/2.0/pcs/superfile2")) {
            if (!"upload".equals(q.get("method")) || !"tmpfile".equals(q.get("type"))
                    || !"fake-upload".equals(q.get("uploadid")) || !pending.equals(q.get("path")))
                throw new AssertionError("upload params");
            byte[] body=read(x.getRequestBody());
            byte[] separator="\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
            int start=index(body,separator,0)+4;
            String boundary=x.getRequestHeaders().getFirst("Content-Type").split("boundary=")[1];
            int end=index(body,("\r\n--"+boundary).getBytes(StandardCharsets.US_ASCII),start);
            if (start<4 || end<start) throw new AssertionError("multipart");
            byte[] chunk=Arrays.copyOfRange(body,start,end);
            parts.put(Integer.parseInt(q.get("partseq")),chunk); uploads++;
            if (sliceError) { json(x,new JSONObject().put("error_code",111).put("md5",md5(chunk))); return; }
            JSONObject reply=sliceNoErrno?new JSONObject():ok();
            json(x,reply.put("md5",badSlice?"bad":md5(chunk))); return;
        }
        if (path.equals("/rest/2.0/xpan/multimedia")) {
            metaRequests++;
            String fsids=q.get("fsids"); long id=Long.parseLong(fsids.substring(1,fsids.length()-1));
            for (String p:files.keySet()) if (id(p)==id) {
                JSONObject meta=entry(p,false).put("dlink",origin+"/download?id="+id);
                json(x,ok().put("list",new JSONArray().put(meta))); return;
            }
            throw new AssertionError("unknown id");
        }
        if (path.equals("/download")) {
            downloads++;
            if (!"pan.baidu.com".equals(x.getRequestHeaders().getFirst("User-Agent"))) throw new AssertionError();
            if (badRedirect) {
                x.getResponseHeaders().add("Location","https://example.invalid/?access_token="+TOKEN);
                x.sendResponseHeaders(302,-1); x.close(); return;
            }
            long id=Long.parseLong(q.get("id"));
            for (String p:files.keySet()) if (id(p)==id) {
                byte[] b=files.get(p); if (shortDownload && b.length>0) b=Arrays.copyOf(b,b.length-1);
                String range=x.getRequestHeaders().getFirst("Range");
                if (range!=null) {
                    rangeRequests++;
                    if (rangeRequests>1 && x.getRequestHeaders().getFirst("If-Match")!=null
                            && !"\"stable\"".equals(x.getRequestHeaders().getFirst("If-Match")))
                        throw new AssertionError("conditional range");
                    if (expired) { expired=false; reply(x,403,new byte[0]); return; }
                    if (!ignoreRange) {
                        String[] ends=range.substring("bytes=".length()).split("-");
                        int from=Integer.parseInt(ends[0]), to=Integer.parseInt(ends[1]);
                        if (changeRange) { version++; changeRange=false; }
                        x.getResponseHeaders().add("Content-Range","bytes "+from+"-"+(badRange?to-1:to)+"/"+b.length);
                        if (!noEtag) x.getResponseHeaders().add("ETag",differentEtag?"\"changed\"":"\"stable\"");
                        reply(x,206,Arrays.copyOfRange(b,from,to+1)); return;
                    }
                }
                reply(x,200,b); return;
            }
        }
        throw new AssertionError("unexpected endpoint "+path);
    }
    private static int index(byte[] data,byte[] needle,int from) {
        outer: for (int i=from;i<=data.length-needle.length;i++) {
            for (int j=0;j<needle.length;j++) if (data[i+j]!=needle[j]) continue outer;
            return i;
        }
        return -1;
    }
    private static String parent(String p) { int i=p.lastIndexOf('/'); return i<0?"":p.substring(0,i); }
    private static long id(String p) { return (p.hashCode() & 0x7fffffffL)+1; }
    private JSONObject entry(String p,boolean dir) throws Exception {
        byte[] b=files.get(p);
        return new JSONObject().put("path",p).put("server_filename",p.substring(p.lastIndexOf('/')+1))
                .put("fs_id",id(p)).put("isdir",dir?1:0).put("size",dir?0:b.length)
                .put("server_mtime",noVersion?0:version).put("md5",dir||noVersion?"":md5(b));
    }
    private void start() throws Exception {
        dirs.add(ROOT);
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",x->{ try { handle(x); } catch (Throwable e) {
            failure.compareAndSet(null,e); try { reply(x,500,new byte[0]); } catch (Exception ignored) {}
        }});
        server.start(); origin="http://127.0.0.1:"+server.getAddress().getPort();
    }
    interface Action { void run() throws Exception; }
    private static void fails(Action a) throws Exception {
        try { a.run(); } catch (IOException e) {
            if (e.getMessage()!=null && e.getMessage().contains(TOKEN)) throw new AssertionError("token leaked");
            return;
        }
        throw new AssertionError("expected IOException");
    }
    private static void check(boolean b,String m) { if (!b) throw new AssertionError(m); }
    private static void remove(File f) {
        File[] children=f.listFiles(); if (children!=null) for (File c:children) remove(c);
        f.delete();
    }
    private void run() throws Exception {
        start();
        File temp=Files.createTempDirectory("baidu-test-").toFile();
        try (Baidu b=new Baidu(TOKEN,ROOT,temp,origin,origin)) {
            check(Baidu.account(TOKEN,origin,origin).equals("123456789012345"),"account");
            b.check();
            fails(()->b.entries("../outside")); fails(()->b.mkdir("/outside"));
            fails(()->b.size("%2e%2e/outside")); fails(()->b.mkdir("a//b"));
            b.mkdir("照片/影片"); b.mkdir("照片/影片");
            check(b.entries("").contains("照片/"),"directory listing");
            byte[] data=new byte[4*1024*1024+127]; new Random(7).nextBytes(data);
            String name="照片/影片/测试.mp4";
            b.put(name,new ByteArrayInputStream(data),-1,"video/mp4");
            check(uploads==2 && b.size(name)==data.length,"multipart upload");
            fails(()->b.get(name,100));
            check(Arrays.equals(b.get(name,data.length),data),"download");
            File cached=b.fetch(name,temp,data.length*2L);
            int before=downloads;
            check(cached.length()==data.length && cached.equals(b.fetch(name,temp,data.length*2L))
                    && downloads==before,"cache reuse");
            int beforeMeta=metaRequests, beforeRanges=rangeRequests;
            Baidu.Reader reader=b.open(name,new File(temp,"range"),100);
            check(reader.size()==data.length,"reader size");
            byte[] sample=new byte[32];
            expired=true;
            check(reader.readAt(0,sample,0,16)==16 && Arrays.equals(Arrays.copyOf(sample,16),Arrays.copyOf(data,16)),
                    "range and refresh");
            int afterFirst=rangeRequests;
            check(afterFirst==beforeRanges+2,"one expired retry");
            check(reader.readAt(8,sample,0,16)==16 && rangeRequests==afterFirst,"block reuse");
            check(reader.readAt(1024*1024-8,sample,0,16)==16 &&
                    Arrays.equals(Arrays.copyOf(sample,16),Arrays.copyOfRange(data,1024*1024-8,1024*1024+8)),
                    "cross-block read");
            reader.readAt(2*1024*1024,sample,0,1);
            reader.readAt(3*1024*1024,sample,0,1);
            int beforeEvict=rangeRequests;
            reader.readAt(0,sample,0,1);
            check(rangeRequests==beforeEvict+1,"LRU eviction");
            check(metaRequests==beforeMeta+2,"strong ETag avoids repeated metadata");
            badRange=true;
            fails(()->reader.readAt(4L*1024*1024,sample,0,1)); badRange=false;
            reader.close(); fails(()->reader.readAt(0,sample,0,1));
            try (Baidu.Reader guarded=b.open(name,new File(temp,"guarded"),100)) {
                guarded.readAt(0,sample,0,1);
                differentEtag=true;
                fails(()->guarded.readAt(1024*1024,sample,0,1)); differentEtag=false;
            }
            noEtag=true; changeRange=true;
            try (Baidu.Reader guarded=b.open(name,new File(temp,"guarded"),100)) {
                fails(()->guarded.readAt(0,sample,0,1));
            }
            noEtag=false; changeRange=false;
            ignoreRange=true;
            try (Baidu.Reader fallback=b.open(name,new File(temp,"full"),data.length)) {
                int beforeFull=downloads;
                check(fallback.readAt(100,sample,0,16)==16 &&
                        Arrays.equals(Arrays.copyOf(sample,16),Arrays.copyOfRange(data,100,116)),"full fallback");
                fallback.readAt(200,sample,0,16);
                check(downloads==beforeFull+1,"single full download");
            }
            try (Baidu.Reader tooBig=b.open(name,new File(temp,"small"),100)) {
                fails(()->tooBig.readAt(0,sample,0,1));
            }
            ignoreRange=false;
            noVersion=true;
            try (Baidu.Reader unversioned=b.open(name,new File(temp,"unversioned"),data.length)) {
                int beforeFull=downloads;
                check(unversioned.readAt(0,sample,0,1)==1 && downloads==beforeFull,"unversioned full cache");
            }
            noVersion=false;
            byte[] changed={1,2,3,4};
            sliceNoErrno=true;
            b.put(name,new ByteArrayInputStream(changed),changed.length,"application/octet-stream");
            sliceNoErrno=false;
            File fresh=b.fetch(name,temp,data.length*2L);
            check(!fresh.equals(cached) && Arrays.equals(Files.readAllBytes(fresh.toPath()),changed),"version key");
            fails(()->b.fetch(name,temp,2));
            fails(()->b.put("bad",new ByteArrayInputStream(changed),2,""));
            badSlice=true;
            fails(()->b.put("bad",new ByteArrayInputStream(changed),4,"")); badSlice=false;
            sliceError=true;
            fails(()->b.put("bad",new ByteArrayInputStream(changed),4,"")); sliceError=false;
            badRedirect=true; fails(()->b.get(name,4)); badRedirect=false;
            shortDownload=true; fails(()->b.get(name,4)); shortDownload=false;
            b.close(); fails(()->b.check());
            check(failure.get()==null,"server failure "+failure.get());
            File[] leftovers=temp.listFiles((d,n)->n.endsWith(".part"));
            check(leftovers!=null && leftovers.length==0,"temporary upload cleanup");
        } finally { server.stop(0); remove(temp); }
    }
    public static void main(String[] args) throws Exception {
        new BaiduTest().run(); System.out.println("Baidu offline integration tests passed");
    }
}
