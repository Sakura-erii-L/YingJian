package com.yingjian.ar;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.graphics.*;
import android.media.*;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;
import org.opencv.core.Mat;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Single-target playback. Camera and the vision index are confined to one scan generation. */
public final class Scan extends Screen {
    private static final ExecutorService CLEANUP=Executors.newCachedThreadPool();
    final Handler main=new Handler(Looper.getMainLooper());
    String mode,wanted;
    boolean foreground,asked,ready,played,manualPause,trackingPaused,muted,full,ending,rendering;
    volatile long generation;
    long seen,startedAt,lockedAt,firstPaint;
    int matchedPoints,windowFrames,analysisFps;
    long windowStart;
    boolean diagnostics;
    TextView stats;
    float[] quad;
    float photoAspect=1, videoAspect=16f/9;
    TextView status,headline,play,speaker,expand,time;
    SeekBar seek;
    LinearLayout controls;
    FrameLayout panel;
    ArView view;
    Surface videoSurface;
    volatile Recognition recognition;
    Clip active;
    Album.Card target;
    AudioManager manager;
    AudioFocusRequest focus;
    boolean holdingFocus=false,seeking=false;
    final class Recognition implements AutoCloseable {
        final Vision engine;
        final HashMap<String,Float> aspects=new HashMap<>();
        boolean closed;
        Recognition(){Album.cv();engine=new Vision();}
        void index(String id){
            Album.Card d=Album.get(Scan.this).find(id);if(d==null)return;
            Bitmap b=d.image(1024);Mat g=Album.gray(b);
            try{engine.add(id,g);aspects.put(id,(float)b.getWidth()/b.getHeight());}
            catch(IllegalArgumentException ignored){}
            finally{g.release();b.recycle();}
        }
        synchronized Vision.Result find(Mat g,long t){return closed?null:engine.process(g,t);}
        @Override public synchronized void close(){if(!closed){closed=true;engine.close();}}
    }
    static final class Clip {
        final MediaPlayer mp=new MediaPlayer();
        volatile CloudFiles remote;volatile MediaDataSource data;volatile boolean canceled,bound;
        synchronized void set(Context c,Album.Card d)throws Exception{
            if(canceled)return;
            if(d.kind==Album.SAMPLE){
                try(AssetFileDescriptor asset=c.getAssets().openFd("lake.mp4")){mp.setDataSource(asset.getFileDescriptor(),asset.getStartOffset(),asset.getLength());}
            }else if(d.kind==Album.LOCAL){
                if(d.media.startsWith("import:")){
                    String name=d.media.substring(7);if(!name.matches("[a-z0-9-]+[.]bin"))throw new IOException("备份路径无效");
                    mp.setDataSource(new File(Trim.folder(c),name).getAbsolutePath());
                }else if(d.media.startsWith("clip:")){
                    String name=d.media.substring(5);if(!name.matches("[a-z0-9-]+[.]mp4"))throw new IOException("片段路径无效");
                    mp.setDataSource(new File(Trim.folder(c),name).getAbsolutePath());
                }else if(d.media.startsWith("voice:")){
                    String name=d.media.substring(6);if(!name.matches("[a-zA-Z0-9_-]+[.]m4a"))throw new IOException("录音路径无效");
                    mp.setDataSource(new File(new File(c.getFilesDir(),"voices"),name).getAbsolutePath());
                }else{
                    Uri u=Uri.parse(d.media);if(!"content".equals(u.getScheme()))throw new IOException("本机媒体地址无效");
                    mp.setDataSource(c,u);
                }
            }else{
                remote=new CloudFiles(c,d.kind,d.account);
                if(Offline.exists(c,d)){mp.setDataSource(Offline.file(c,d).getAbsolutePath());return;}
                data=remote.source(d.media);if(!canceled)mp.setDataSource(data);
            }
        }
        void dispose(){
            canceled=true;
            CLEANUP.execute(()->{
                if(remote!=null)remote.close();
                synchronized(this){
                    try{mp.release();}catch(Exception ignored){}
                    try{if(data!=null)data.close();}catch(Exception ignored){}
                    if(remote!=null)remote.close();
                }
            });
        }
    }
    @Override protected void onCreate(Bundle b){
        super.onCreate(b);mode=getIntent().getStringExtra("mode");wanted=getIntent().getStringExtra("id");
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        manager=(AudioManager)getSystemService(AUDIO_SERVICE);
        focus=new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setOnAudioFocusChangeListener(change->{if(change<0&&ready){manualPause=true;pause();}},main).build();
        panel=new FrameLayout(this);root(panel,true);
    }
    void build(){
        panel.removeAllViews();
        LinearLayout top=row();pad(top,13,11);top.setBackgroundColor(0xe0123833);
        top.addView(button("‹  返回",0x26ffffff,WHITE,this::finish));
        headline=text(mode==null?"扫描照片":"demo".equals(mode)?"内置斜拍示例":"shot".equals(mode)?"实拍图识别":"播放预览",17,WHITE,true);
        headline.setGravity(Gravity.END);headline.setMaxLines(1);headline.setEllipsize(android.text.TextUtils.TruncateAt.END);
        flex(top,headline,9);panel.addView(top,new FrameLayout.LayoutParams(MATCH,WRAP,Gravity.TOP));
        stats=text("",12,WHITE,false);pad(stats,10,5);stats.setBackgroundColor(0xd0123833);
        stats.setGravity(Gravity.CENTER);stats.setVisibility(diagnostics?View.VISIBLE:View.GONE);
        FrameLayout.LayoutParams statParams=new FrameLayout.LayoutParams(MATCH,WRAP,Gravity.TOP);statParams.topMargin=dp(70);
        panel.addView(stats,statParams);
        headline.setOnClickListener(v->{diagnostics=!diagnostics;stats.setVisibility(diagnostics?View.VISIBLE:View.GONE);});
        LinearLayout bottom=column();bottom.setBackgroundColor(0xf0123833);pad(bottom,15,14);
        status=put(bottom,text("正在准备识别…",14,0xffdeefe7,false),WRAP,0);status.setGravity(Gravity.CENTER);
        controls=put(bottom,column(),WRAP,5);controls.setVisibility(View.GONE);
        LinearLayout clock=put(controls,row(),WRAP,4);
        seek=new SeekBar(this);seek.setMax(1000);seek.setProgressTintList(android.content.res.ColorStateList.valueOf(GOLD));
        seek.setThumbTintList(android.content.res.ColorStateList.valueOf(GOLD));flex(clock,seek,0);
        time=text("00:00",12,WHITE,false);clock.addView(time);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onStartTrackingTouch(SeekBar s){seeking=true;}
            public void onProgressChanged(SeekBar s,int val,boolean from){}
            public void onStopTrackingTouch(SeekBar s){seeking=false;if(ready)try{MediaPlayer p=active.mp;p.seekTo((long)(p.getDuration()*s.getProgress()/1000d),MediaPlayer.SEEK_CLOSEST_SYNC);}catch(Exception ignored){}}
        });
        LinearLayout buttons=put(controls,row(),WRAP,6);
        play=button("播放",GOLD,INK,this::toggle);speaker=button("声音",0x26ffffff,WHITE,this::toggleMute);
        expand=button("全屏",0x26ffffff,WHITE,this::toggleFull);
        flex(buttons,play,0);flex(buttons,speaker,7);flex(buttons,expand,7);
        panel.addView(bottom,new FrameLayout.LayoutParams(MATCH,WRAP,Gravity.BOTTOM));
    }
    @Override protected void onResume(){
        super.onResume();foreground=true;build();
        if(mode==null&&checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED){
            status.setText("相机仅用于识别已绑定照片。");
            if(!asked){asked=true;requestPermissions(new String[]{Manifest.permission.CAMERA},7);}
            else showPermission();return;
        }
        begin();
    }
    void showPermission(){status.setText("需要相机权限。点这里打开应用设置，也可返回选择实拍图。");
        status.setOnClickListener(v->startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName()))));}
    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] answers){
        super.onRequestPermissionsResult(code,permissions,answers);
        if(!foreground||view!=null)return;
        if(answers.length>0&&answers[0]==0)begin();else showPermission();
    }
    void begin(){
        startedAt=SystemClock.elapsedRealtime();lockedAt=firstPaint=windowStart=0;matchedPoints=windowFrames=analysisFps=0;
        long token=++generation;ending=false;full=false;manualPause=false;trackingPaused=false;seeking=false;
        ArView.Listener listener=new ArView.Listener(){
            public void onVideoSurface(Surface s){
                if(token!=generation)return;videoSurface=s;
                if(active!=null&&active.bound)try{active.mp.setSurface(s);}catch(Exception ignored){}
                else if(target!=null&&active==null)load(target);
            }
            public void onCameraError(String message){if(token==generation){status.setText(message);pause();}}
            public void onFrame(Mat g,long t){
                Recognition r=recognition;if(token!=generation||r==null||full)return;
                try{Vision.Result result=r.find(g,t);
                    main.post(()->{
                        if(generation!=token||full)return;
                        if(windowStart==0){startedAt=windowStart=t;}
                        if(t-windowStart>=1000){analysisFps=(int)Math.round(1000d*windowFrames/(t-windowStart));windowStart=t;windowFrames=0;}
                        windowFrames++;
                        if(result!=null&&result.confirmed)accept(result.id,result.quad,r.aspects.get(result.id),result.inliers);
                    });
                }catch(RuntimeException e){main.post(()->{if(token==generation)status.setText("识别暂时中断，请退出后重试");});}
            }
        };
        view=new ArView(this,listener);panel.addView(view,0,new FrameLayout.LayoutParams(MATCH,MATCH));
        io.execute(()->{
            Recognition r=null;
            try{
                r=new Recognition();Album album=Album.get(this);
                List<String> ids=wanted==null?album.ids():Collections.singletonList(wanted);
                for(int i=0;i<Math.min(Album.ACTIVE_LIMIT,ids.size());i++){
                    if(token!=generation){r.close();return;}r.index(ids.get(i));
                }
                if(r.aspects.isEmpty()&&!"preview".equals(mode))throw new IOException("没有可识别的照片，请先添加一张细节丰富的照片");
                Bitmap still=null;Vision.Result found=null;
                if(mode!=null){
                    if("demo".equals(mode)){byte[] bytes=Album.asset(this,"scene.jpg");still=BitmapFactory.decodeByteArray(bytes,0,bytes.length);}
                    else if("preview".equals(mode))still=album.find(wanted).image(1024);
                    else still=Album.decode(this,getIntent().getData(),1280);
                    if(!"preview".equals(mode)){
                        Mat gray=Album.gray(still);
                        try{long ts=SystemClock.elapsedRealtime();r.find(gray,ts);found=r.find(gray,ts+90);}finally{gray.release();}
                    }
                }
                final Recognition core=r;final Bitmap scene=still;final Vision.Result match=found;
                main.post(()->{
                    if(token!=generation){CLEANUP.execute(core::close);return;}
                    recognition=core;
                    if(scene==null){status.setText("请将整张照片移入画面，避开反光");view.start();}
                    else{
                        view.startStill(scene);
                        if("preview".equals(mode))accept(wanted,new float[]{0,0,1,0,1,1,0,1},(float)scene.getWidth()/scene.getHeight(),0);
                        else if(match!=null&&match.confirmed)accept(match.id,match.quad,core.aspects.get(match.id),match.inliers);
                        else status.setText("未找到唯一匹配。请换一个角度，或从相册单独识别。");
                        scene.recycle();
                    }
                });
            }catch(Exception|LinkageError e){
                if(r!=null)r.close();main.post(()->{if(token==generation)status.setText(explain(e));});
            }
        });
        main.post(tick);
    }
    void accept(String id,float[] corners,float aspect,int pts){
        long now=SystemClock.elapsedRealtime();
        boolean change=target==null||!id.equals(target.id);boolean rewind=now-seen>5000;
        matchedPoints=pts;seen=now;quad=corners;photoAspect=aspect;
        if(change){
            lockedAt=now;release();target=Album.get(this).find(id);if(target==null)return;
            headline.setText(target.title);status.setText(pts>0?"已锁定照片  ·  "+pts+" 个匹配点":"加载中…");
            controls.setVisibility(View.VISIBLE);play.setEnabled(false);
            expand.setVisibility(target.audio?View.GONE:View.VISIBLE);
            speaker.setVisibility(target.audio||target.kind==Album.SAMPLE?View.GONE:View.VISIBLE);
            if(videoSurface!=null)load(target);
        }else if(ready&&trackingPaused){
            trackingPaused=false;
            if(rewind&&!manualPause)try{active.mp.seekTo(0);}catch(Exception ignored){}
            if(!manualPause)startPlaying();else updateStatus();
        }
        render();
    }
    void load(Album.Card d){
        if(active!=null)return;
        firstPaint=0;final Clip clip=new Clip();active=clip;MediaPlayer p=clip.mp;
        muted=!d.audio;manualPause=d.audio;trackingPaused=false;rendering=false;ready=false;played=false;ending=false;
        play.setText("加载中");play.setEnabled(false);speaker.setEnabled(false);expand.setEnabled(false);seek.setEnabled(false);
        speaker.setText("开声音");expand.setText("全屏");seek.setProgress(0);time.setText("00:00");
        if(Offline.cloud(d)&&!Offline.exists(this,d))status.setText("正在从 "+d.label()+" 读取媒体…");
        p.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build());
        p.setOnVideoSizeChangedListener((mp,w,h)->{if(active==clip&&w>0&&h>0){videoAspect=(float)w/h;render();}});
        p.setOnInfoListener((mp,what,extra)->{if(clip!=active)return true;
            if(what==MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START){if(firstPaint==0)firstPaint=SystemClock.elapsedRealtime();rendering=true;render();}
            if(what==MediaPlayer.MEDIA_INFO_BUFFERING_START)status.setText("正在缓冲…");
            if(what==MediaPlayer.MEDIA_INFO_BUFFERING_END)updateStatus();return true;});
        p.setOnErrorListener((mp,a,b)->{if(active==clip)fail("播放失败，请检查网络、授权或媒体格式");return true;});
        p.setOnCompletionListener(mp->{if(active==clip){ending=true;manualPause=true;played=false;play.setText("重播");abandon();updateStatus();}});
        p.setOnPreparedListener(mp->{if(active!=clip)return;
            ready=true;play.setEnabled(true);speaker.setEnabled(true);expand.setEnabled(true);seek.setEnabled(mp.getDuration()>0);
            if(!d.audio&&mp.getVideoWidth()>0)videoAspect=(float)mp.getVideoWidth()/mp.getVideoHeight();
            if(d.kind==Album.SAMPLE)p.setLooping(true);play.setText("播放");
            trackingPaused=mode==null&&!full&&SystemClock.elapsedRealtime()-seen>1100;
            if(!manualPause&&!trackingPaused)startPlaying();else updateStatus();
        });
        CLEANUP.execute(()->{
            try{
                clip.set(getApplicationContext(),d);
                main.post(()->{
                    if(clip!=active)return;
                    try{clip.bound=true;p.setSurface(videoSurface);p.prepareAsync();}
                    catch(Exception e){fail(explain(e));}
                });
            }catch(Exception e){main.post(()->{if(active==clip)fail(explain(e));});}
        });
    }
    void fail(String msg){
        release();status.setText(msg);play.setEnabled(true);play.setText("重试");expand.setEnabled(false);speaker.setEnabled(false);render();
    }
    void updateStatus(){
        if(target==null)return;
        if(trackingPaused)status.setText("已暂停，请重新对准照片");
        else if(target.audio)status.setText(ending?"录音已结束":played?"正在播放声音，可移开镜头":"点击播放，聆听这张照片");
        else status.setText(ending?"播放完毕":full?"全屏播放":played?"demo".equals(mode)?"已识别示例  ·  视频随照片透视贴合":"正在播放  ·  "+target.label():"已暂停");
    }
    void render(){
        if(view==null)return;
        boolean show=ready&&rendering&&target!=null&&!target.audio;
        view.overlay(show?quad:null,photoAspect,videoAspect,target==null||target.cover,show&&full);
    }
    void toggle(){
        if(active==null&&target!=null){load(target);return;}
        if(!ready)return;
        if(played){manualPause=true;pause();}
        else{
            if(trackingPaused&&!full&&!target.audio){full=true;expand.setText("贴回照片");}
            trackingPaused=false;manualPause=false;startPlaying();
        }
    }
    void toggleMute(){
        if(!ready)return;
        if(muted&&played&&!getFocus())return;muted=!muted;
        if(muted)abandon();speaker.setText(muted?"开声音":"静音");float val=muted?0:1;active.mp.setVolume(val,val);
    }
    void toggleFull(){full=!full;expand.setText(full?"贴回照片":"全屏");if(!full&&mode==null){quad=null;seen=SystemClock.elapsedRealtime();}
        render();updateStatus();}
    boolean getFocus(){
        if(!holdingFocus)holdingFocus=manager.requestAudioFocus(focus)==AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        if(!holdingFocus)toast("系统当前无法播放声音");return holdingFocus;
    }
    void abandon(){if(holdingFocus){manager.abandonAudioFocusRequest(focus);holdingFocus=false;}}
    void startPlaying(){
        if(!ready||(!muted&&!getFocus()))return;
        try{
            MediaPlayer p=active.mp;if(ending)p.seekTo(0);ending=false;float volume=muted?0:1;p.setVolume(volume,volume);p.start();
            played=true;play.setText("暂停");updateStatus();render();
        }catch(Exception e){fail(explain(e));}
    }
    void pause(){
        if(ready&&played)try{active.mp.pause();}catch(Exception ignored){}
        played=false;abandon();if(ready){play.setText("播放");updateStatus();}
    }
    void release(){
        abandon();
        if(active!=null){Clip old=active;active=null;if(played)try{old.mp.pause();}catch(Exception ignored){}old.dispose();}
        ready=played=rendering=ending=false;
    }
    static String duration(int ms){return String.format(Locale.US,"%02d:%02d",ms/60000,ms/1000%60);}
    final Runnable tick=new Runnable(){@Override public void run(){
        if(!foreground)return;
        if(diagnostics){
            String lock=lockedAt>0?(lockedAt-startedAt)+" ms":"—";
            String first=firstPaint>=lockedAt&&lockedAt>0?(firstPaint-lockedAt)+" ms":"—";
            stats.setText("最近匹配 "+matchedPoints+" 点   ·   分析 "+analysisFps+" 帧/秒\n锁定 "+lock+"   ·   首帧 "+first);
        }
        if(ready){
            long gap=SystemClock.elapsedRealtime()-seen;
            if(mode==null&&!full&&!target.audio){
                if(gap>400&&quad!=null){quad=null;render();}
                if(gap>1100&&!trackingPaused){trackingPaused=true;pause();}
            }
            if(!seeking)try{
                int at=active.mp.getCurrentPosition(),max=active.mp.getDuration();
                if(!rendering&&played&&at>100&&!target.audio){rendering=true;render();}
                if(max>0){seek.setProgress((int)(1000L*at/max));time.setText(duration(at)+" / "+duration(max));}
            }catch(Exception ignored){}
        }
        main.postDelayed(this,180);
    }};
    @Override protected void onPause(){
        foreground=false;++generation;main.removeCallbacks(tick);release();
        Recognition old=recognition;recognition=null;
        if(view!=null){view.stop();panel.removeView(view);view=null;}
        if(old!=null)CLEANUP.execute(old::close);
        target=null;videoSurface=null;quad=null;super.onPause();
    }
}
