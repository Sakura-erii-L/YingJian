package com.yingjian.ar;

import android.content.*;
import android.database.Cursor;
import android.database.sqlite.*;
import android.graphics.*;
import android.net.Uri;
import android.util.Base64;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;
import org.opencv.android.Utils;
import org.opencv.core.Mat;
import org.opencv.imgproc.Imgproc;

/** Each record has a compact JPEG for rebuilding ORB, never a source video blob. */
final class Album extends SQLiteOpenHelper {
    static final int LOCAL=0, DAV=1, DRIVE=2, SAMPLE=3, BAIDU=4, ACTIVE_LIMIT=32;
    static final String DEMO="sample";
    static class Card {
        String id=UUID.randomUUID().toString(), title="", media="", account="";
        boolean audio,cover=true;
        int kind,quality;
        byte[] photo;
        String label(){return kind==BAIDU?"百度网盘":kind==SAMPLE?"示例":kind==DAV?"WebDAV":kind==DRIVE?"OneDrive":"本机";}
        JSONObject json(boolean withPhoto)throws JSONException {
            JSONObject o=new JSONObject().put("id",id).put("title",title).put("media",media).put("account",account)
                .put("audio",audio).put("cover",cover).put("kind",kind).put("quality",quality);
            if(withPhoto)o.put("jpeg",Base64.encodeToString(photo,Base64.NO_WRAP));
            return o;
        }
        static Card parse(JSONObject o) throws JSONException{
            Card d=new Card();
            d.id=o.getString("id"); d.title=o.getString("title"); d.media=o.getString("media");
            d.account=o.getString("account");d.audio=o.getBoolean("audio");d.cover=o.getBoolean("cover");
            d.kind=o.getInt("kind");d.quality=o.getInt("quality");
            return d;
        }
        Bitmap image(int edge){
            BitmapFactory.Options b=new BitmapFactory.Options();
            b.inJustDecodeBounds=true;
            BitmapFactory.decodeByteArray(photo,0,photo.length,b);
            if(b.outWidth<16||b.outHeight<16||Math.max(b.outHeight,b.outWidth)>1600)throw new IllegalArgumentException("参考图损坏");
            b.inJustDecodeBounds=false; b.inSampleSize=1;
            while(Math.max(b.outWidth,b.outHeight)/b.inSampleSize>edge*1.6f)b.inSampleSize*=2;
            Bitmap bm=BitmapFactory.decodeByteArray(photo,0,photo.length,b);
            if(bm==null)throw new IllegalArgumentException("参考图读取失败");
            return bm;
        }
    }
    static synchronized void cv(){
        if(!loaded){System.loadLibrary("opencv_java4"); loaded=true;}
    }
    private static boolean loaded=false;
    static Mat gray(Bitmap b){
        cv(); Mat rgba=new Mat(),gray=new Mat();
        try{Utils.bitmapToMat(b,rgba);Imgproc.cvtColor(rgba,gray,Imgproc.COLOR_RGBA2GRAY);return gray;}
        finally{rgba.release();}
    }
    static int quality(Card d){
        Bitmap b=d.image(1100); Mat g=gray(b);
        try{return Vision.quality(g);}finally{b.recycle();g.release();}
    }
    static Bitmap decode(Context c,Uri uri,int edge)throws IOException {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.getContentResolver(),uri),(decoder,info,source)->{
            int w=info.getSize().getWidth(),h=info.getSize().getHeight();
            float s=Math.min(1f,edge/(float)Math.max(w,h));
            decoder.setTargetSize(Math.max(1,Math.round(w*s)),Math.max(1,Math.round(h*s)));
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
        });
    }
    static byte[] jpeg(Bitmap b)throws IOException{
        if(b==null||Math.min(b.getWidth(),b.getHeight())<64)throw new IOException("图像太小，请选择清晰照片");
        float s=Math.min(1f,1024f/Math.max(b.getWidth(),b.getHeight()));
        Bitmap rgb=Bitmap.createBitmap(Math.round(b.getWidth()*s),Math.round(b.getHeight()*s),Bitmap.Config.ARGB_8888);
        Canvas cc=new Canvas(rgb); cc.drawColor(Color.WHITE);
        cc.drawBitmap(b,null,new Rect(0,0,rgb.getWidth(),rgb.getHeight()),new Paint(Paint.FILTER_BITMAP_FLAG));
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        if(!rgb.compress(Bitmap.CompressFormat.JPEG,88,out))throw new IOException("不能生成参考图");
        rgb.recycle();return out.toByteArray();
    }
    static byte[] asset(Context c,String n)throws IOException {
        try(InputStream in=c.getAssets().open(n);ByteArrayOutputStream out=new ByteArrayOutputStream()){
            byte[] buf=new byte[8192];int m;
            while((m=in.read(buf))!=-1)out.write(buf,0,m);return out.toByteArray();
        }
    }
    private final Context app;
    private static Album instance;
    static synchronized Album get(Context c){
        if(instance==null)instance=new Album(c.getApplicationContext());return instance;
    }
    private Album(Context c){super(c,"photos.db",null,1);app=c;}
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE cards(id TEXT PRIMARY KEY,meta TEXT NOT NULL,photo BLOB NOT NULL,changed INTEGER NOT NULL)");
        try{
            Card d=new Card();d.id=DEMO;d.kind=SAMPLE;d.title="湖畔来信";d.media="lake.mp4";d.photo=asset(app,"lake.jpg");
            store(db,d);
        }catch(Exception e){throw new IllegalStateException("示例初始化失败",e);}
    }
    public void onUpgrade(SQLiteDatabase db,int old,int now){throw new IllegalStateException("未识别的数据库版本");}
    private void store(SQLiteDatabase db,Card d)throws Exception{
        if(d.photo==null||d.photo.length>1500000)throw new IOException("参考图超过限制");
        ContentValues v=new ContentValues();v.put("id",d.id);v.put("meta",d.json(false).toString());
        v.put("photo",d.photo);v.put("changed",System.currentTimeMillis());
        db.replaceOrThrow("cards",null,v);
    }
    void save(Card d)throws Exception{
        Card previous=find(d.id);
        store(getWritableDatabase(),d);
        if(previous!=null&&Offline.cloud(previous)&&!Offline.file(app,previous).equals(Offline.file(app,d)))
            Offline.forget(app,previous);
    }
    void remove(String id){getWritableDatabase().delete("cards","id=?",new String[]{id});}
    List<String> ids(){
        List<String> out=new ArrayList<>();
        try(Cursor c=getReadableDatabase().rawQuery("SELECT id FROM cards ORDER BY changed DESC,rowid DESC",null)){
            while(c.moveToNext())out.add(c.getString(0));
        }return out;
    }
    Card find(String id){
        if(id==null)return null;
        try(Cursor c=getReadableDatabase().query("cards",new String[]{"meta","photo"},"id=?",new String[]{id},null,null,null)){
            if(!c.moveToFirst())return null;Card d=Card.parse(new JSONObject(c.getString(0)));d.photo=c.getBlob(1);return d;
        }catch(JSONException e){throw new IllegalStateException("相册记录无法读取");}
    }
    /** Remote data is never allowed to inject local URIs. Restore is all-or-nothing. */
    int merge(JSONArray records,int provider,String key,boolean overwrite)throws Exception{
        if(provider!=DAV&&provider!=DRIVE&&provider!=BAIDU)throw new IOException("请选择网盘");
        SQLiteDatabase db=getWritableDatabase();int count=0;db.beginTransaction();
        try{
            for(int i=0;i<records.length();i++){
                JSONObject o=records.getJSONObject(i);Card d=Card.parse(o);
                if(!UUID.fromString(d.id).toString().equals(d.id)||d.kind!=provider||!d.account.equals(key)||
                    d.title.length()>90||d.media.length()>1500||d.media.contains("..")||d.media.startsWith("/")||d.media.contains(":")||d.media.isEmpty())
                    throw new IOException("备份内容或网盘账号不匹配，恢复已取消");
                Card old=find(d.id);
                if(old!=null&&(!overwrite||!key.equals(old.account)||old.kind!=provider))continue;
                d.photo=Base64.decode(o.getString("jpeg"),Base64.NO_WRAP);
                d.image(240).recycle();store(db,d);count++;
            }
            db.setTransactionSuccessful();return count;
        }finally{db.endTransaction();}
    }
}
