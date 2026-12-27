package com.yingjian.ar;

import android.content.Context;
import android.graphics.*;
import android.view.*;
import android.widget.FrameLayout;

/** Hardware video layer, clipped to the detected paper quadrilateral. */
final class VideoPlane extends FrameLayout implements TextureView.SurfaceTextureListener {
    private final ArView.Listener callback;
    private final TextureView texture;
    private Surface surface;
    private final Path mask=new Path();
    private final Matrix warp=new Matrix();
    private boolean visibleLayer,full,cover;
    private float photo=1,video=1,frame=1;
    private boolean fit;
    private float[] corners;
    private boolean stopped;
    VideoPlane(Context context, ArView.Listener callback){
        super(context);this.callback=callback;
        texture=new TextureView(context);texture.setOpaque(false);
        texture.setSurfaceTextureListener(this);
        addView(texture,new LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.MATCH_PARENT));
    }
    @Override public void onSurfaceTextureAvailable(SurfaceTexture t,int width,int height){
        if(stopped)return;
        surface=new Surface(t);callback.onVideoSurface(surface);update();
    }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture t,int w,int h){update();}
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture t){release();return true;}
    @Override public void onSurfaceTextureUpdated(SurfaceTexture t){}
    void stop(){stopped=true;release();}
    private void release(){if(surface!=null){surface.release();surface=null;}}
    void place(float[] q,float frameAspect,boolean still,float photoAspect,float videoAspect,boolean crop,boolean fullscreen){
        corners=q;frame=frameAspect;fit=still;photo=photoAspect;video=videoAspect;cover=crop;full=fullscreen;
        update();
    }
    @Override protected void onSizeChanged(int w,int h,int ow,int oh){super.onSizeChanged(w,h,ow,oh);update();}
    private void update(){
        int w=getWidth(),h=getHeight();
        if(w==0||h==0||stopped)return;
        visibleLayer=false;invalidate();
        float viewport=(float)w/h;
        float[] q=full?new float[]{0,0,1,0,1,1,0,1}:corners;
        if(ArMath.homography(q)==null)return;
        float[] scale=full?new float[]{1,1}:fit?ArMath.centerFit(frame,viewport):ArMath.centerCrop(frame,viewport);
        float[] screen=new float[8];
        mask.reset();
        for(int i=0;i<4;i++){
            float x=screen[2*i]=w*(.5f+(q[2*i]-.5f)*scale[0]);
            float y=screen[2*i+1]=h*(.5f+(q[2*i+1]-.5f)*scale[1]);
            if(i==0)mask.moveTo(x,y);else mask.lineTo(x,y);
        }
        mask.close();
        // The source rectangle is the part of the video corresponding to the entire target.
        float[] region=ArMath.videoScale(full?viewport:photo,video,!full&&cover);
        float l=w*(1-region[0])/2f,t=h*(1-region[1])/2f;
        float[] source={l,t,w-l,t,w-l,h-t,l,h-t};
        if(!warp.setPolyToPoly(source,0,screen,0,4))return;
        texture.setTransform(warp);visibleLayer=true;
    }
    @Override protected void dispatchDraw(Canvas c){
        if(stopped)return;
        // TextureView creates its SurfaceTexture on first draw. The decoder must be
        // able to start while the first visible frame is still pending.
        if(!visibleLayer){if(surface==null)super.dispatchDraw(c);return;}
        int count=c.save();c.clipPath(mask);c.drawColor(Color.BLACK);super.dispatchDraw(c);c.restoreToCount(count);
    }
}
