package com.yingjian.ar;

import java.io.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import android.content.*;
import android.net.Uri;
import android.media.MediaDataSource;
import org.json.*;

/** A connection always belongs to precisely one provider and account. */
final class CloudFiles implements AutoCloseable {
    static final String ROOT="YingJian-v1";
    static final long MB=1024L*1024;
    final Baidu baidu;
    final Dav dav;
    final Drive drive;
    final String key;
    final int kind;
    final Context ctx;
    static JSONObject settings(Context c){
        try{return new JSONObject(Vault.read(c,"dav"));}catch(Exception e){return new JSONObject();}
    }
    static boolean available(Context c,int k){
        return k==Album.BAIDU?BaiduSetup.connected(c):k==Album.DRIVE?Drive.connected(c):k==Album.DAV&&settings(c).has("url");
    }
    static String hash(String str)throws Exception{
        return android.util.Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(str.getBytes(StandardCharsets.UTF_8)),android.util.Base64.NO_WRAP|android.util.Base64.URL_SAFE);
    }
    CloudFiles(Context c,int provider,String expected)throws Exception{
        ctx=c.getApplicationContext();kind=provider;
        if(!available(c,kind))throw new IOException("请在网盘设置中连接对应账号");
        if(kind==Album.BAIDU){
            JSONObject s=BaiduSetup.session(ctx);
            key=s.getString("key");dav=null;drive=null;
            baidu=new Baidu(s.getString("token"),s.getString("root"),ctx.getCacheDir());
        }else if(kind==Album.DAV){
            baidu=null;
            JSONObject obj=settings(ctx);
            String base=obj.getString("url");
            key=hash("dav"+base.replaceAll("/+$","")+"\n"+obj.getString("user"));
            dav=new Dav(base,obj.getString("user"),obj.getString("password"));drive=null;
        }else{
            baidu=null;key=hash("drive"+Drive.account(ctx));drive=new Drive(ctx);dav=null;
        }
        if(expected!=null&&!expected.equals(key)){close();throw new IOException("相册使用了另一网盘账号或地址，请切回原账号");}
    }
    static File cache(Context c,int kind){return new File(c.getCacheDir(),"media-"+kind);}
    static long bytes(File f) {
        if(!f.isDirectory())return f.length();long t=0;File[] files=f.listFiles();
        if(files!=null)for(File child:files)t+=bytes(child);return t;
    }
    static void clear(File f){
        File[] all=f.listFiles();if(all!=null)for(File q:all)clear(q);f.delete();
    }
    MediaDataSource source(String path)throws Exception{
        File dir=cache(ctx,kind);dir.mkdirs();
        long budget=ctx.getSharedPreferences("ui",0).getInt("mb",200)*MB;
        if(baidu!=null){
            Baidu.Reader reader=baidu.open(path,dir,budget);
            return new MediaDataSource(){
                public long getSize(){return reader.size();}
                public int readAt(long pos,byte[] buf,int off,int len)throws IOException{
                    return reader.readAt(pos,buf,off,len);
                }
                public void close()throws IOException{reader.close();}
            };
        }
        if(drive!=null)return drive.open(path,dir,budget);
        Dav.Reader r=dav.open(path,dir,budget);
        return new MediaDataSource(){
            public long getSize(){return r.size();}
            public int readAt(long pos,byte[] buffer,int off,int len)throws IOException{return r.readAt(pos,buffer,off,len);}
            public void close()throws IOException{r.close();}
        };
    }
    long size(String rel)throws Exception{return baidu!=null?baidu.size(rel):dav!=null?dav.size(rel):drive.size(rel);}
    void mkdir(String rel)throws Exception{if(baidu!=null)baidu.mkdir(rel);else if(dav!=null)dav.mkdir(rel);else drive.mkdir(rel);}
    void upload(String rel,InputStream in,long n,String mime)throws Exception{
        if(baidu!=null)baidu.put(rel,in,n,mime);else if(dav!=null)dav.put(rel,in,n,mime);else drive.put(rel,in,n,mime);
        long actual=size(rel);if(actual<=0||(n>=0&&actual!=n))throw new IOException("上传后长度不符，旧记录已保留");
    }
    byte[] get(String rel,int max)throws Exception{return baidu!=null?baidu.get(rel,max):dav!=null?dav.get(rel,max):drive.get(rel,max);}
    void writeJson(String rel,byte[] body)throws Exception{
        upload(rel,new ByteArrayInputStream(body),body.length,"application/json");
        if(!Arrays.equals(get(rel,body.length+1),body))throw new IOException("网盘校验失败，请再次尝试");
    }
    static byte[] jsonBytes(JSONObject value){return value.toString().getBytes(StandardCharsets.UTF_8);}
    private static final int LIMIT=6*1024*1024;
    // Write immutable parts before changing the small pointer. Single editor, explicit publish.
    int backup()throws Exception{
        Album a=Album.get(ctx);mkdir(ROOT);String revision=UUID.randomUUID().toString();
        String base=ROOT+"/"+revision;mkdir(base);
        int total=0,part=0,amount=0;JSONArray entries=new JSONArray();
        for(String id:a.ids()){
            Album.Card d=a.find(id);if(d==null||d.kind!=kind||!key.equals(d.account))continue;
            entries.put(d.json(true));amount+=d.photo.length;total++;
            if(amount>2400000||entries.length()>=40){
                writeJson(base+"/"+(part++)+".json",jsonBytes(new JSONObject().put("items",entries)));
                entries=new JSONArray();amount=0;
            }
        }
        if(entries.length()>0)writeJson(base+"/"+(part++)+".json",jsonBytes(new JSONObject().put("items",entries)));
        if(total==0)throw new IOException("当前网盘没有已绑定的照片，不覆盖旧备份");
        byte[] header=jsonBytes(new JSONObject().put("schema",1).put("revision",revision).put("parts",part).put("count",total).put("account",key));
        writeJson(base+"/index.json",header);
        writeJson(ROOT+"/latest.json",header);
        return total;
    }
    int restore()throws Exception{
        JSONObject head=new JSONObject(new String(get(ROOT+"/latest.json",64000),StandardCharsets.UTF_8));
        if(head.getInt("schema")!=1||!key.equals(head.getString("account")))throw new IOException("备份版本或账号不同");
        int parts=head.getInt("parts"),count=head.getInt("count");
        if(parts<1||parts>500||count<=0||count>20000)throw new IOException("备份清单超出限制");
        String rev=UUID.fromString(head.getString("revision")).toString();int loaded=0,seen=0;
        // Stage remote reads before the transaction, so a timeout cannot expose a partial album.
        File stage=File.createTempFile("restore-", ".tmp", ctx.getCacheDir());
        try{
            try(DataOutputStream out=new DataOutputStream(new BufferedOutputStream(new FileOutputStream(stage)))){
                for(int i=0;i<parts;i++){
                    byte[] data=get(ROOT+"/"+rev+"/"+i+".json",LIMIT);
                    if(stage.getUsableSpace()<data.length+32*MB)throw new IOException("恢复所需空间不足");
                    out.writeInt(data.length);out.write(data);
                }
            }
            Album album=Album.get(ctx);
            android.database.sqlite.SQLiteDatabase db=album.getWritableDatabase();
            db.beginTransaction();
            try(DataInputStream in=new DataInputStream(new BufferedInputStream(new FileInputStream(stage)))){
                for(int i=0;i<parts;i++){
                    int len=in.readInt();
                    if(len<=0||len>LIMIT)throw new IOException("备份分片已损坏");
                    byte[] data=new byte[len];in.readFully(data);
                    JSONArray records=new JSONObject(new String(data,StandardCharsets.UTF_8)).getJSONArray("items");
                    if(records.length()>40)throw new IOException("备份分片过大");
                    loaded+=album.merge(records,kind,key,false);seen+=records.length();
                }
                if(seen!=count)throw new IOException("备份数量异常，请核对相册");
                db.setTransactionSuccessful();
                return loaded;
            }finally{db.endTransaction();}
        }finally{stage.delete();}
    }
    public void close(){try{if(baidu!=null)baidu.close();else if(dav!=null)dav.close();else drive.close();}catch(Exception ignored){}}
}
