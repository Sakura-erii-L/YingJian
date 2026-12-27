package com.yingjian.ar;

import android.content.Context;
import android.net.Uri;
import java.io.*;
import java.util.UUID;

/** For personal users with the Baidu client but no developer application. */
final class BundleIO {
    static final int IMPORT=71,EXPORT=72;
    static InputStream local(Context c,Album.Card d)throws Exception{
        if(d==null||d.kind!=Album.LOCAL)throw new IOException("只能导出本机媒体");
        if(d.media.matches("voice:[a-zA-Z0-9_-]+[.]m4a"))
            return new FileInputStream(new File(new File(c.getFilesDir(),"voices"),d.media.substring(6)));
        if(d.media.matches("clip:[a-z0-9-]+[.]mp4"))
            return new FileInputStream(new File(Trim.folder(c),d.media.substring(5)));
        if(d.media.matches("import:[a-z0-9-]+[.]bin"))
            return new FileInputStream(new File(Trim.folder(c),d.media.substring(7)));
        if(!d.media.startsWith("content://"))throw new IOException("无法定位本机媒体");
        return c.getContentResolver().openInputStream(Uri.parse(d.media));
    }
    static void write(Context c,Album.Card d,Uri file)throws Exception{
        try(InputStream media=local(c,d);OutputStream out=c.getContentResolver().openOutputStream(file,"wt")){
            if(media==null||out==null)throw new IOException("无法读写备份文件");
            Transfer.pack(new Transfer.Item(d.title,d.cover,d.audio,d.photo),media,out);
        }
    }
    static String read(Context c,Uri file)throws Exception{
        File dir=Trim.folder(c);
        if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("无法创建导入目录");
        File target=new File(dir,UUID.randomUUID()+".bin");boolean saved=false;
        try{
            Transfer.Item item;
            try(InputStream in=c.getContentResolver().openInputStream(file);FileOutputStream out=new FileOutputStream(target)){
                if(in==null)throw new IOException("无法读取备份包");
                item=Transfer.unpack(in,out);out.getFD().sync();
            }
            Album.Card d=new Album.Card();d.title=item.title;d.photo=item.image;d.audio=item.audio;d.cover=item.cover;
            d.quality=Album.quality(d);d.kind=Album.LOCAL;d.media="import:"+target.getName();
            if(d.quality<50)throw new IOException("参考图特征点不足");
            Album.get(c).save(d);saved=true;return item.title;
        }finally{if(!saved)target.delete();}
    }
}
