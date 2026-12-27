package com.yingjian.ar;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.opencv.android.Utils;
import org.opencv.core.Mat;
import org.opencv.core.MatOfPoint;
import org.opencv.core.MatOfPoint2f;
import org.opencv.core.Point;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** Full-height paper crop and perspective correction editor. OpenCV must be initialized. */
public final class PhotoCrop {
    public interface Callback { void onDone(Bitmap result); }
    private static final int CREAM=0xfff8f8f3, TEAL=0xff103d36, GOLD=0xffffdb8f;
    private static final int MUTED=0xff52665f, BORDER=0xffd2d9d1, DARK=0xff172d28;
    private static final float[] FULL={0,0,1,0,1,1,0,1};

    private PhotoCrop() {}

    public static void show(Activity host, Bitmap image, Callback callback) {
        if (image == null || image.isRecycled() || callback == null)
            throw new IllegalArgumentException("A valid bitmap and callback are required");
        new Editor(host, image, callback).show();
    }

    private static int dp(Context c, float d) {
        return Math.round(d*c.getResources().getDisplayMetrics().density);
    }
    private static GradientDrawable bg(Context c, int color, int border, float radius) {
        GradientDrawable b=new GradientDrawable();
        b.setColor(color); b.setCornerRadius(dp(c,radius));
        if (border != 0) b.setStroke(dp(c,1),border);
        return b;
    }
    private static TextView text(Context c, String value, float size, int color, boolean bold) {
        TextView t=new TextView(c);
        t.setText(value); t.setTextSize(size); t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        t.setGravity(Gravity.CENTER_VERTICAL);
        return t;
    }
    private static TextView action(Context c, String label, boolean primary, Runnable run) {
        TextView t=text(c,label,15,TEAL,true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c,12),0,dp(c,12),0);
        t.setBackground(bg(c,primary ? GOLD : CREAM,primary ? 0 : BORDER,14));
        t.setOnClickListener(v -> run.run());
        t.setFocusable(true);
        return t;
    }
    private static LinearLayout.LayoutParams weighted(int height) {
        return new LinearLayout.LayoutParams(0,height,1);
    }

    private static final class Editor {
        final Activity host;
        final Bitmap original;
        final Callback callback;
        Bitmap image;
        float[] quad, initial;
        float ratio;
        boolean busy;
        Dialog dialog;
        CropCanvas canvas;
        TextView status;
        TextView cancel;
        LinearLayout controls;
        final TextView[] ratios=new TextView[3];

        Editor(Activity host, Bitmap image, Callback callback) {
            this.host=host; this.original=image; this.image=image; this.callback=callback;
            initial=detect(image); quad=initial.clone();
        }
        void show() {
            dialog=new Dialog(host, android.R.style.Theme_Material_Light_NoActionBar);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            LinearLayout root=new LinearLayout(host);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(CREAM);
            root.setPadding(dp(host,16),dp(host,10),dp(host,16),dp(host,12));

            LinearLayout header=new LinearLayout(host);
            header.setGravity(Gravity.CENTER_VERTICAL);
            TextView title=text(host,"校正照片",23,TEAL,true);
            header.addView(title,new LinearLayout.LayoutParams(0,dp(host,46),1));
            cancel=action(host,"取消",false,() -> { if (!busy) dialog.dismiss(); });
            header.addView(cancel,dp(host,68),dp(host,40));
            root.addView(header,ViewGroup.LayoutParams.MATCH_PARENT,dp(host,48));
            status=text(host,"拖动四角对齐纸张边缘，自动校正透视",14,MUTED,false);
            root.addView(status,ViewGroup.LayoutParams.MATCH_PARENT,dp(host,32));

            canvas=new CropCanvas(host,this);
            canvas.setBackground(bg(host,0xffe4e9e2,0,16));
            LinearLayout.LayoutParams cp=new LinearLayout.LayoutParams(-1,0,1);
            cp.topMargin=dp(host,8); cp.bottomMargin=dp(host,12);
            root.addView(canvas,cp);

            controls=new LinearLayout(host);
            controls.setOrientation(LinearLayout.VERTICAL);
            TextView caption=text(host,"输出比例",14,TEAL,true);
            controls.addView(caption,-1,dp(host,24));
            LinearLayout row=new LinearLayout(host);
            String[] labels={"自由","横向 3:2","纵向 2:3"};
            float[] values={0,1.5f,2f/3f};
            for (int i=0;i<3;i++) {
                final int index=i;
                ratios[i]=action(host,labels[i],false,() -> { ratio=values[index]; styleRatios(); });
                LinearLayout.LayoutParams p=weighted(dp(host,38));
                if (i>0) p.leftMargin=dp(host,7);
                row.addView(ratios[i],p);
            }
            controls.addView(row,-1,dp(host,38));
            styleRatios();
            LinearLayout tools=new LinearLayout(host);
            TextView rotate=action(host,"旋转 90°",false,this::rotate);
            TextView reset=action(host,"重置",false,this::reset);
            TextView originalButton=action(host,"使用原图",false,this::useOriginal);
            tools.addView(rotate,weighted(dp(host,42)));
            LinearLayout.LayoutParams p1=weighted(dp(host,42)); p1.leftMargin=dp(host,7);
            tools.addView(reset,p1);
            LinearLayout.LayoutParams p2=weighted(dp(host,42)); p2.leftMargin=dp(host,7);
            tools.addView(originalButton,p2);
            LinearLayout.LayoutParams tp=new LinearLayout.LayoutParams(-1,dp(host,42));
            tp.topMargin=dp(host,9); controls.addView(tools,tp);
            TextView apply=action(host,"应用校正",true,this::apply);
            LinearLayout.LayoutParams ap=new LinearLayout.LayoutParams(-1,dp(host,48));
            ap.topMargin=dp(host,9); controls.addView(apply,ap);
            root.addView(controls,-1,-2);
            dialog.setContentView(root);
            Window window=dialog.getWindow();
            if (window != null) {
                window.setBackgroundDrawable(new ColorDrawable(CREAM));
                window.setStatusBarColor(TEAL);
                window.setNavigationBarColor(TEAL);
            }
            dialog.show();
            if (window != null) window.setLayout(-1,-1);
        }
        void styleRatios() {
            int selected=ratio==0 ? 0 : ratio>1 ? 1 : 2;
            for (int i=0;i<3;i++)
                ratios[i].setBackground(bg(host,i==selected ? GOLD : CREAM,
                        i==selected ? 0 : BORDER,14));
        }
        void rotate() {
            if (busy) return;
            Matrix m=new Matrix(); m.postRotate(90);
            image=Bitmap.createBitmap(image,0,0,image.getWidth(),image.getHeight(),m,true);
            float[] q=new float[8]; int[] order={3,0,1,2};
            for (int i=0;i<4;i++) {
                q[2*i]=1-quad[2*order[i]+1]; q[2*i+1]=quad[2*order[i]];
            }
            quad=q; canvas.invalidate();
        }
        void reset() {
            if (busy) return;
            image=original; quad=initial.clone(); ratio=0; styleRatios(); canvas.invalidate();
        }
        void useOriginal() {
            if (busy) return;
            int[] size=limit(original.getWidth(),original.getHeight());
            Bitmap result=size[0]==original.getWidth() && size[1]==original.getHeight()
                    ? original : Bitmap.createScaledBitmap(original,size[0],size[1],true);
            dialog.dismiss(); callback.onDone(result);
        }
        void apply() {
            if (busy) return;
            busy=true;
            dialog.setCancelable(false);
            cancel.setEnabled(false);
            controls.setAlpha(.55f);
            setEnabledRecursive(controls,false);
            canvas.setEnabled(false);
            status.setText("正在校正照片…");
            Bitmap source=image; float[] points=quad.clone(); float target=ratio;
            new Thread(() -> {
                Bitmap result=null;
                try { result=warp(source,points,target); } catch (RuntimeException ignored) { }
                final Bitmap out=result;
                host.runOnUiThread(() -> {
                    if (host.isFinishing() || host.isDestroyed() || !dialog.isShowing()) {
                        if (out != null) out.recycle();
                        return;
                    }
                    if (out == null) {
                        busy=false; dialog.setCancelable(true);
                        cancel.setEnabled(true);
                        controls.setAlpha(1); setEnabledRecursive(controls,true);
                        canvas.setEnabled(true); status.setText("校正失败，请调整四角后重试");
                    } else {
                        dialog.dismiss(); callback.onDone(out);
                    }
                });
            },"Photo-Crop").start();
        }
    }

    private static void setEnabledRecursive(View view, boolean enabled) {
        view.setEnabled(enabled);
        if (view instanceof ViewGroup) {
            ViewGroup g=(ViewGroup)view;
            for (int i=0;i<g.getChildCount();i++) setEnabledRecursive(g.getChildAt(i),enabled);
        }
    }

    private static final class CropCanvas extends View {
        final Editor editor;
        final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        final Path path=new Path();
        final RectF rect=new RectF();
        int dragging=-1;
        float offsetX,offsetY;
        CropCanvas(Context c, Editor e) { super(c); editor=e; setContentDescription("拖动照片的四个角调整裁剪范围"); }
        void imageRect() {
            float margin=dp(getContext(),20);
            float w=Math.max(1,getWidth()-2*margin), h=Math.max(1,getHeight()-2*margin);
            float scale=Math.min(w/editor.image.getWidth(),h/editor.image.getHeight());
            float iw=editor.image.getWidth()*scale, ih=editor.image.getHeight()*scale;
            rect.set((getWidth()-iw)/2,(getHeight()-ih)/2,(getWidth()+iw)/2,(getHeight()+ih)/2);
        }
        float x(int i) { return rect.left+editor.quad[2*i]*rect.width(); }
        float y(int i) { return rect.top+editor.quad[2*i+1]*rect.height(); }
        @Override protected void onDraw(Canvas c) {
            super.onDraw(c); imageRect();
            paint.setStyle(Paint.Style.FILL); paint.setColor(Color.WHITE);
            c.drawBitmap(editor.image,null,rect,paint);
            path.reset(); path.setFillType(Path.FillType.EVEN_ODD);
            path.addRect(rect,Path.Direction.CW);
            path.moveTo(x(0),y(0));
            for (int i=1;i<4;i++) path.lineTo(x(i),y(i));
            path.close(); paint.setColor(0x880c2823); c.drawPath(path,paint);
            path.reset(); path.moveTo(x(0),y(0));
            for (int i=1;i<4;i++) path.lineTo(x(i),y(i));
            path.close();
            paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(dp(getContext(),2));
            paint.setColor(GOLD); c.drawPath(path,paint);
            paint.setStrokeWidth(dp(getContext(),1)); paint.setColor(0xaaffdb8f);
            for (int k=1;k<=2;k++) {
                float t=k/3f;
                c.drawLine(lerp(x(0),x(1),t),lerp(y(0),y(1),t),
                        lerp(x(3),x(2),t),lerp(y(3),y(2),t),paint);
                c.drawLine(lerp(x(0),x(3),t),lerp(y(0),y(3),t),
                        lerp(x(1),x(2),t),lerp(y(1),y(2),t),paint);
            }
            for (int i=0;i<4;i++) {
                paint.setStyle(Paint.Style.FILL); paint.setColor(TEAL);
                c.drawCircle(x(i),y(i),dp(getContext(),11),paint);
                paint.setColor(GOLD); c.drawCircle(x(i),y(i),dp(getContext(),8),paint);
                paint.setColor(TEAL); c.drawCircle(x(i),y(i),dp(getContext(),3),paint);
            }
        }
        @Override public boolean onTouchEvent(MotionEvent event) {
            if (!isEnabled() || editor.busy) return false;
            imageRect();
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    float best=dp(getContext(),38);
                    dragging=-1;
                    for (int i=0;i<4;i++) {
                        float d=(float)Math.hypot(event.getX()-x(i),event.getY()-y(i));
                        if (d<best) { best=d; dragging=i; }
                    }
                    if (dragging<0) return false;
                    offsetX=x(dragging)-event.getX(); offsetY=y(dragging)-event.getY();
                    getParent().requestDisallowInterceptTouchEvent(true); return true;
                case MotionEvent.ACTION_MOVE:
                    if (dragging<0) return false;
                    float[] q=editor.quad.clone();
                    q[2*dragging]=clamp((event.getX()+offsetX-rect.left)/rect.width());
                    q[2*dragging+1]=clamp((event.getY()+offsetY-rect.top)/rect.height());
                    if (valid(q)) { editor.quad=q; invalidate(); }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    dragging=-1; getParent().requestDisallowInterceptTouchEvent(false);
                    performClick(); return true;
                default: return true;
            }
        }
        @Override public boolean performClick() { super.performClick(); return true; }
    }
    private static float lerp(float a,float b,float t) { return a+(b-a)*t; }
    private static float clamp(float n) { return Math.max(0,Math.min(1,n)); }
    private static boolean valid(float[] q) {
        float area=0;
        for (int i=0;i<4;i++) {
            int a=2*i,b=2*((i+1)%4),c=2*((i+2)%4);
            float dx=q[b]-q[a], dy=q[b+1]-q[a+1];
            if (dx*dx+dy*dy<.0025f) return false;
            if (dx*(q[c+1]-q[b+1])-dy*(q[c]-q[b])<.0005f) return false;
            area+=q[a]*q[b+1]-q[b]*q[a+1];
        }
        return area>.02f;
    }
    private static int[] limit(double w,double h) {
        double s=Math.min(1,1400/Math.max(w,h));
        return new int[] {Math.max(2,(int)Math.round(w*s)),Math.max(2,(int)Math.round(h*s))};
    }
    private static double distance(float[] q,int a,int b,int w,int h) {
        return Math.hypot((q[2*a]-q[2*b])*w,(q[2*a+1]-q[2*b+1])*h);
    }
    private static Bitmap warp(Bitmap bitmap,float[] q,float ratio) {
        int w=bitmap.getWidth(), h=bitmap.getHeight();
        double ow=(distance(q,0,1,w,h)+distance(q,3,2,w,h))/2;
        double oh=(distance(q,0,3,w,h)+distance(q,1,2,w,h))/2;
        if (ratio>0) {
            double area=ow*oh;
            ow=Math.sqrt(area*ratio); oh=Math.sqrt(area/ratio);
        }
        int[] size=limit(ow,oh);
        Mat rgba=new Mat(), dst=new Mat(), transform=null;
        MatOfPoint2f srcPts=new MatOfPoint2f(), dstPts=new MatOfPoint2f();
        try {
            Utils.bitmapToMat(bitmap,rgba);
            Point[] src=new Point[4];
            for (int i=0;i<4;i++) src[i]=new Point(q[2*i]*(w-1),q[2*i+1]*(h-1));
            srcPts.fromArray(src);
            dstPts.fromArray(new Point(0,0),new Point(size[0]-1,0),
                    new Point(size[0]-1,size[1]-1),new Point(0,size[1]-1));
            transform=Imgproc.getPerspectiveTransform(srcPts,dstPts);
            Imgproc.warpPerspective(rgba,dst,transform,new Size(size[0],size[1]),Imgproc.INTER_LINEAR);
            Bitmap result=Bitmap.createBitmap(size[0],size[1],Bitmap.Config.ARGB_8888);
            Utils.matToBitmap(dst,result);
            return result;
        } finally {
            rgba.release(); dst.release(); srcPts.release(); dstPts.release();
            if (transform != null) transform.release();
        }
    }

    // Find a large convex paper boundary at reduced resolution. Fall back to a small inset.
    private static float[] detect(Bitmap bitmap) {
        float[] fallback={.02f,.02f,.98f,.02f,.98f,.98f,.02f,.98f};
        int w=bitmap.getWidth(), h=bitmap.getHeight();
        float scale=Math.min(1,640f/Math.max(w,h));
        Bitmap small=Bitmap.createScaledBitmap(bitmap,Math.max(2,Math.round(w*scale)),
                Math.max(2,Math.round(h*scale)),true);
        Mat rgba=new Mat(), gray=new Mat(), edges=new Mat(), hierarchy=new Mat();
        Mat kernel=Imgproc.getStructuringElement(Imgproc.MORPH_RECT,new Size(5,5));
        List<MatOfPoint> contours=new ArrayList<MatOfPoint>();
        try {
            Utils.bitmapToMat(small,rgba);
            Imgproc.cvtColor(rgba,gray,Imgproc.COLOR_RGBA2GRAY);
            Imgproc.GaussianBlur(gray,gray,new Size(5,5),0);
            Imgproc.Canny(gray,edges,45,135);
            Imgproc.morphologyEx(edges,edges,Imgproc.MORPH_CLOSE,kernel);
            Imgproc.findContours(edges,contours,hierarchy,Imgproc.RETR_LIST,Imgproc.CHAIN_APPROX_SIMPLE);
            double best=0; float[] found=fallback;
            double total=(double)small.getWidth()*small.getHeight();
            for (MatOfPoint contour : contours) {
                double area=Math.abs(Imgproc.contourArea(contour));
                if (area<total*.25 || area>total*.97 || area<best) continue;
                MatOfPoint2f curve=new MatOfPoint2f(contour.toArray());
                MatOfPoint2f approx=new MatOfPoint2f();
                MatOfPoint polygon=null;
                try {
                    Imgproc.approxPolyDP(curve,approx,.02*Imgproc.arcLength(curve,true),true);
                    if (approx.total()!=4) continue;
                    Point[] pts=approx.toArray();
                    polygon=new MatOfPoint(pts);
                    if (!Imgproc.isContourConvex(polygon)) continue;
                    float[] q=order(pts,small.getWidth(),small.getHeight());
                    if (valid(q)) { found=q; best=area; }
                } finally {
                    curve.release(); approx.release(); if (polygon != null) polygon.release();
                }
            }
            return found;
        } catch (RuntimeException e) { return fallback; }
        finally {
            for (MatOfPoint c : contours) c.release();
            rgba.release(); gray.release(); edges.release(); hierarchy.release(); kernel.release();
            if (small!=bitmap) small.recycle();
        }
    }
    private static float[] order(Point[] points,int w,int h) {
        final double cx=(points[0].x+points[1].x+points[2].x+points[3].x)/4;
        final double cy=(points[0].y+points[1].y+points[2].y+points[3].y)/4;
        List<Point> p=new ArrayList<Point>(Arrays.asList(points));
        Collections.sort(p,new Comparator<Point>() {
            public int compare(Point a,Point b) {
                return Double.compare(Math.atan2(a.y-cy,a.x-cx),Math.atan2(b.y-cy,b.x-cx));
            }
        });
        int start=0;
        for (int i=1;i<4;i++)
            if (p.get(i).x+p.get(i).y<p.get(start).x+p.get(start).y) start=i;
        float[] q=new float[8];
        for (int i=0;i<4;i++) {
            Point v=p.get((start+i)%4);
            q[2*i]=clamp((float)(v.x/w)); q[2*i+1]=clamp((float)(v.y/h));
        }
        return q;
    }
}
