package com.yingjian.ar;

import android.content.Context;
import android.media.MediaDataSource;
import java.io.*;

/** Explicit personal copies, always separate from the evictable playback cache. */
final class Offline {
    private Offline(){}
    static boolean cloud(Album.Card d){return d.kind==Album.BAIDU||d.kind==Album.DAV||d.kind==Album.DRIVE;}
    static File dir(Context c,int kind){return new File(c.getFilesDir(),"offline-"+kind);}
    static File file(Context c,Album.Card d){
        if(!cloud(d))return null;
        try{
            String key=CloudFiles.hash(d.account+"\n"+d.id+"\n"+d.media);
            return new File(dir(c,d.kind),key+".media");
        }catch(Exception e){throw new IllegalStateException("无法生成离线文件名",e);}
    }
    static boolean exists(Context c,Album.Card d){
        File f=file(c,d);return f!=null&&f.isFile()&&f.length()>0;
    }
    static void forget(Context c,Album.Card d){
        File f=file(c,d);if(f!=null&&f.isFile())f.delete();
    }
    static long download(Context c,Album.Card d)throws Exception{
        File target=file(c,d),parent=target.getParentFile();
        if(!parent.isDirectory()&&!parent.mkdirs())throw new IOException("无法创建离线目录");
        try(CloudFiles cloud=new CloudFiles(c,d.kind,d.account)){
            long size=cloud.size(d.media);
            if(size<1||size>500*CloudFiles.MB)throw new IOException("离线文件须在 500 MB 以内");
            if(parent.getUsableSpace()<size*2+32*CloudFiles.MB)throw new IOException("剩余空间不足，下载时请预留两倍文件大小及 32 MB 空间");
            File tmp=File.createTempFile("pin-", ".tmp",parent);
            try{
                try(MediaDataSource src=cloud.source(d.media);FileOutputStream out=new FileOutputStream(tmp)){
                    if(src.getSize()!=size)throw new IOException("媒体大小发生变化，请重试");
                    byte[] block=new byte[65536];long at=0;
                    while(at<size){
                        int n=src.readAt(at,block,0,(int)Math.min(block.length,size-at));
                        if(n<=0)throw new IOException("媒体读取中断");
                        out.write(block,0,n);at+=n;
                    }
                    out.getFD().sync();
                }
                if(tmp.length()!=size||!tmp.renameTo(target))throw new IOException("离线文件保存失败");
                return size;
            }finally{tmp.delete();}
        }
    }
}
