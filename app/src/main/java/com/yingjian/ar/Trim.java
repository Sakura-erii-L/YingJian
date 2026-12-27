package com.yingjian.ar;

import android.content.Context;
import android.media.*;
import android.net.Uri;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.UUID;

/** Lossless temporal excerpt. Start on the preceding random-access frame. */
final class Trim {
    private Trim(){}
    static File folder(Context ctx){return new File(ctx.getFilesDir(),"clips");}
    static File cut(Context ctx,Uri uri,long startMs,long endMs)throws IOException{
        if(startMs<0||endMs-startMs<500)throw new IOException("截取范围至少需要半秒");
        File folder=folder(ctx);
        if(!folder.isDirectory()&&!folder.mkdirs())throw new IOException("无法创建片段目录");
        File dest=new File(folder,UUID.randomUUID()+".mp4");
        MediaExtractor ex=new MediaExtractor();
        MediaMuxer mux=null;
        boolean ok=false;
        try{
            ex.setDataSource(ctx,uri,null);
            int vid=-1,aud=-1;
            for(int i=0;i<ex.getTrackCount();i++){
                String type=ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if(type==null)continue;
                if(type.startsWith("video/")&&vid==-1)vid=i;
                if(type.startsWith("audio/")&&aud==-1)aud=i;
            }
            if(vid<0||!"video/avc".equals(ex.getTrackFormat(vid).getString(MediaFormat.KEY_MIME))||
                    (aud>=0&&!"audio/mp4a-latm".equals(ex.getTrackFormat(aud).getString(MediaFormat.KEY_MIME))))
                throw new IOException("暂时只可截取 H.264 视频及 AAC 音轨。请取消截取或先转换格式");
            MediaFormat vf=ex.getTrackFormat(vid);
            mux=new MediaMuxer(dest.getAbsolutePath(),MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if(vf.containsKey(MediaFormat.KEY_ROTATION))mux.setOrientationHint(vf.getInteger(MediaFormat.KEY_ROTATION));
            int video=mux.addTrack(vf),audio=aud>=0?mux.addTrack(ex.getTrackFormat(aud)):-1;
            mux.start();
            ex.selectTrack(vid);
            ex.seekTo(startMs*1000L,MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            long base=ex.getSampleTime();
            if(base<0||base>=endMs*1000L||(ex.getSampleFlags()&MediaExtractor.SAMPLE_FLAG_SYNC)==0)
                throw new IOException("在指定区间内找不到关键帧");
            if(aud>=0){
                ex.selectTrack(aud);ex.seekTo(base,MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            }
            ByteBuffer buffer=ByteBuffer.allocateDirect(512*1024);
            MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
            int frames=0;
            do{
                int track=ex.getSampleTrackIndex();
                long ts=ex.getSampleTime();
                if(track<0||ts>=endMs*1000L)break;
                if(ts<base)continue;
                int flags=ex.getSampleFlags();
                if((flags&(MediaExtractor.SAMPLE_FLAG_ENCRYPTED|MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME))!=0)
                    throw new IOException("此视频不支持直接截取");
                long size=ex.getSampleSize();
                if(size<1||size>16*1024*1024)throw new IOException("视频帧太大或已损坏");
                if(buffer.capacity()<size)buffer=ByteBuffer.allocateDirect((int)size);
                buffer.clear();int count=ex.readSampleData(buffer,0);
                if(count!=size)throw new IOException("视频片段读取失败");
                boolean sync=(flags&MediaExtractor.SAMPLE_FLAG_SYNC)!=0;
                if(track==vid&&frames++==0&&!sync)throw new IOException("片段无法从关键帧开始，请更换起点");
                info.set(0,count,ts-base,sync?MediaCodec.BUFFER_FLAG_KEY_FRAME:0);
                mux.writeSampleData(track==vid?video:audio,buffer,info);
            }while(ex.advance());
            if(frames<2)throw new IOException("截取范围过短");
            mux.stop();ok=true;
            return dest;
        }catch(RuntimeException problem){throw new IOException("截取失败，请取消截取或换用标准 MP4 文件",problem);}
        finally{
            try{ex.release();}catch(Exception ignored){}
            if(mux!=null)try{mux.release();}catch(Exception ignored){}
            if(!ok)dest.delete();
        }
    }
}
