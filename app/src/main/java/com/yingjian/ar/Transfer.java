package com.yingjian.ar;

import java.io.*;
import java.util.zip.*;
import java.nio.charset.StandardCharsets;
import org.json.*;

/** Fixed-order streaming archive: never interpret entry names as filesystem paths. */
final class Transfer {
    private static final long LIMIT=500L*1024*1024;
    private static final String FORMAT="com.yingjian.ar/1";
    static final class Item {
        final String title;
        final boolean cover,audio;
        final byte[] image;
        Item(String n,boolean c,boolean a,byte[] b){title=n;cover=c;audio=a;image=b;}
    }
    static long copy(InputStream in,OutputStream out,long max)throws IOException{
        byte[] b=new byte[65536];long n=0;
        for(int k;(k=in.read(b))!=-1;){
            n+=k;if(n>max)throw new IOException("备份内容过大，单个媒体最多 500 MB");
            out.write(b,0,k);
        }
        if(n==0)throw new IOException("备份中有空文件");return n;
    }
    static void pack(Item item,InputStream media,OutputStream out)throws Exception{
        byte[] meta=new JSONObject().put("format",FORMAT).put("title",item.title)
            .put("audio",item.audio).put("cover",item.cover).toString().getBytes(StandardCharsets.UTF_8);
        try(ZipOutputStream z=new ZipOutputStream(new BufferedOutputStream(out))){
            z.setLevel(Deflater.NO_COMPRESSION);
            z.putNextEntry(new ZipEntry("card.json"));z.write(meta);z.closeEntry();
            z.putNextEntry(new ZipEntry("reference.jpg"));z.write(item.image);z.closeEntry();
            z.putNextEntry(new ZipEntry("media.bin"));copy(media,z,LIMIT);z.closeEntry();
            z.putNextEntry(new ZipEntry("complete"));z.write(1);z.closeEntry();
        }
    }
    private static void expect(ZipInputStream z,String name)throws IOException{
        ZipEntry e=z.getNextEntry();
        if(e==null||!name.equals(e.getName()))throw new IOException("请选择完整的映笺照片备份包");
    }
    static Item unpack(InputStream source,OutputStream media)throws Exception{
        try(ZipInputStream z=new ZipInputStream(new BufferedInputStream(source))){
            ByteArrayOutputStream buf=new ByteArrayOutputStream();
            expect(z,"card.json");copy(z,buf,6400);
            JSONObject meta=new JSONObject(new String(buf.toByteArray(),StandardCharsets.UTF_8));
            String title=meta.getString("title");
            if(!FORMAT.equals(meta.getString("format"))||title.length()>90)throw new IOException("无法识别备份格式");
            expect(z,"reference.jpg");buf.reset();copy(z,buf,1500000);
            expect(z,"media.bin");copy(z,media,LIMIT);
            expect(z,"complete");
            if(z.read()!=1||z.read()!=-1||z.getNextEntry()!=null)throw new IOException("备份内容不完整");
            return new Item(title,meta.getBoolean("cover"),meta.getBoolean("audio"),buf.toByteArray());
        }
    }
}
