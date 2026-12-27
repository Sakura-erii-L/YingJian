package com.yingjian.ar;

import android.app.*;
import android.content.*;
import android.content.res.AssetFileDescriptor;
import android.graphics.*;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;

public final class Edit extends Screen {
    private static final int PHOTO=1,FILE=2,VOICE=3;
    Album.Card card;
    EditText title,path;
    ImageView thumb;
    TextView quality,mediaLabel,save,fromFrame;
    Spinner storage;
    TextView browse;
    CheckBox contain,audio;
    Uri local;
    String voice="",mime="";
    int initialKind;
    long length=-1;
    boolean keep;
    String id;
    @Override protected void onCreate(Bundle b){
        super.onCreate(b);
        id=getIntent().getStringExtra("id");card=Album.get(this).find(id);
        keep=card!=null;if(!keep)card=new Album.Card();initialKind=card.kind;
        layout(keep?"编辑照片":"制作照片");
        title=field("照片名称，例如  海边的夏天");title.setText(card.title);
        section("01   参考画面");
        hint("选择最终打印的画面，也可给翻拍的老照片校正四角。");
        thumb=new ImageView(this);thumb.setBackground(bg(PALE,14));thumb.setClipToOutline(true);
        thumb.setScaleType(ImageView.ScaleType.FIT_CENTER);thumb.setOnClickListener(v->pickPhoto());
        thumb.setContentDescription("选择照片");put(page,thumb,165,11);
        pair(page,soft("选择照片",this::pickPhoto),soft("调整四角",()->{if(card.photo==null)pickPhoto();else crop(card.image(1400));}),8);
        quality=hint("");showPhoto();
        section("02   要播放的内容");
        pair(page,soft("选择音视频",()->choose(new String[]{"audio/*","video/*"},FILE)),soft("录制声音",()->startActivityForResult(new Intent(this,Record.class),VOICE)),9);
        mediaLabel=hint(keep?"已绑定"+card.label()+(card.audio?"音频":"视频")+"，可以直接保留。":"建议使用 MP4 视频、M4A 或 MP3 音频。");
        fromFrame=put(page,soft("从视频选封面",this::framePicker),WRAP,8);fromFrame.setVisibility(View.GONE);
        excerpt=put(page,soft("截取视频片段",this::chooseTrim),WRAP,8);excerpt.setVisibility(View.GONE);
        audio=put(page,new CheckBox(this),WRAP,4);audio.setText("按音频播放，保留原照片");audio.setTextColor(INK);audio.setChecked(card.audio);
        contain=put(page,new CheckBox(this),WRAP,0);contain.setText("完整显示视频，保留黑边");contain.setTextColor(INK);contain.setChecked(!card.cover);
        audio.setOnCheckedChangeListener((v,checked)->contain.setEnabled(!checked));contain.setEnabled(!card.audio);
        section("03   存储位置");
        storage=new Spinner(this);
        String[] choices={"本机文件引用","上传到百度网盘","上传到 WebDAV","上传到 OneDrive","使用百度网盘现有文件","使用 WebDAV 现有文件","使用 OneDrive 现有文件"};
        ArrayAdapter<String> options=new ArrayAdapter<>(this,android.R.layout.simple_spinner_item,choices);
        options.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);storage.setAdapter(options);
        put(page,storage,53,6);
        path=field("相对路径，例如  旅行/海边.mp4");
        if(initialKind!=0)path.setText(card.media);
        browse=put(page,soft("浏览百度网盘目录",()->browseFiles("")),WRAP,9);
        browse.setVisibility(View.GONE);
        storage.setSelection(initialKind==Album.BAIDU?4:initialKind==Album.DAV?5:initialKind==Album.DRIVE?6:
            !keep&&BaiduSetup.connected(this)?1:0);
        TextView help=hint("");
        storage.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){
            public void onItemSelected(AdapterView<?> a,View v,int pos,long row){
                path.setVisibility(pos>=4?View.VISIBLE:View.GONE);
                browse.setVisibility(pos==4?View.VISIBLE:View.GONE);
                if(pos>=4&&keep&&((pos==4&&initialKind!=Album.BAIDU)||(pos==5&&initialKind!=Album.DAV)||(pos==6&&initialKind!=Album.DRIVE)))
                    path.setText("");
                help.setText(pos==0?"本机原片按授权读取，请保留原文件。录音与截取的片段存放在应用内。":
                  pos==4?"从授权的百度网盘目录选择音视频，或填写相对路径。优先分段播放，服务不支持时会在缓存上限内下载完整文件。":
                  pos>=4?"填写相对于所连目录的路径，音频请勾选“按音频播放”。OneDrive 仅限应用目录。":
                  "媒体将上传至所选网盘的 YingJian-v1 文件夹。保存后可在网盘设置中备份相册。");
                save.setText(pos>0&&pos<4?"上传并保存":"保存并预览");
            }
            public void onNothingSelected(AdapterView<?> a){}
        });
        put(page,button("连接或管理网盘",BG,GREEN,()->startActivity(new Intent(this,Cloud.class))),WRAP,3);
        save=put(page,primary("保存并预览",this::commit),WRAP,7);
    }
    void browseFiles(String dir){
        if(!BaiduSetup.connected(this)){toast("请先连接百度网盘");return;}
        task("正在读取百度网盘目录",()->{
            try(CloudFiles files=new CloudFiles(this,Album.BAIDU,null)){return files.baidu.entries(dir);}
        },names->{
            ArrayList<String> paths=new ArrayList<>();
            if(!dir.isEmpty())paths.add("‹  上一级");
            for(String n:names)if(n.endsWith("/")||n.toLowerCase(Locale.ROOT).matches(".*[.](mp4|m4v|mov|mkv|webm|3gp|mp3|aac|m4a|amr|ogg|opus|wav|flac)"))paths.add(n);
            if(paths.isEmpty()){toast("当前目录没有可选音视频");return;}
            new AlertDialog.Builder(this).setTitle(dir.isEmpty()?"百度网盘 · 授权目录":dir)
                .setItems(paths.toArray(new String[0]),(d,i)->{
                    if(i==0&&!dir.isEmpty()){int cut=dir.lastIndexOf('/');browseFiles(cut<0?"":dir.substring(0,cut));return;}
                    String item=(dir.isEmpty()?"":dir+"/")+paths.get(i);
                    if(item.endsWith("/"))browseFiles(item.substring(0,item.length()-1));
                    else{
                        path.setText(item);mediaLabel.setText("百度网盘 · "+paths.get(i));
                        audio.setChecked(item.toLowerCase(Locale.ROOT).matches(".*[.](mp3|aac|m4a|amr|ogg|opus|wav|flac)"));
                    }
                }).setNegativeButton("取消",null).show();
        });
    }
    void pickPhoto(){choose(new String[]{"image/*"},PHOTO);}
    void showPhoto(){
        if(card.photo==null){
            thumb.setVisibility(View.GONE);quality.setText("还没选照片？选取视频后可以提取一帧。");return;
        }
        thumb.setVisibility(View.VISIBLE);thumb.setImageBitmap(card.image(680));
        quality.setText(card.quality+" 个有效特征点  ·  "+(card.quality<90?"细节较少，建议更换照片":"建议实际试扫一次"));
    }
    void crop(Bitmap bm){
        Album.cv();PhotoCrop.show(this,bm,output->task("检查照片细节",()->{
            Album.Card tmp=new Album.Card();tmp.photo=Album.jpeg(output);tmp.quality=Album.quality(tmp);return tmp;
        },tmp->{card.photo=tmp.photo;card.quality=tmp.quality;showPhoto();}));
    }
    void setLocal(String name,boolean sound){
        startMs=endMs=0;excerpt.setText("截取视频片段");excerpt.setVisibility(sound?View.GONE:View.VISIBLE);
        mediaLabel.setText(name);audio.setChecked(sound);keep=false;fromFrame.setVisibility(sound?View.GONE:View.VISIBLE);
        if(storage.getSelectedItemPosition()>=4)storage.setSelection(storage.getSelectedItemPosition()-3);
    }
    @Override protected void onActivityResult(int code,int result,Intent data){
        super.onActivityResult(code,result,data);if(result!=RESULT_OK||data==null)return;
        Uri u=data.getData();
        if(code==PHOTO&&u!=null)task("正在读取照片",()->Album.decode(this,u,1600),this::crop);
        if(code==FILE&&u!=null){
            try{
                getContentResolver().takePersistableUriPermission(u,Intent.FLAG_GRANT_READ_URI_PERMISSION);
                String name="已选媒体";long size=-1;
                try(android.database.Cursor c=getContentResolver().query(u,new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE},null,null,null)){
                    if(c!=null&&c.moveToFirst()){name=c.getString(0);if(!c.isNull(1))size=c.getLong(1);}
                }
                local=u;voice="";length=size;mime=getContentResolver().getType(u);if(mime==null)mime="application/octet-stream";
                setLocal(name,mime.startsWith("audio/"));
            }catch(Exception e){toast("文件无法获得持久读取权限，请先保存到手机文件夹再选择");}
        }
        if(code==VOICE){
            String name=data.getStringExtra("voice");
            if(name==null||!name.matches("[a-zA-Z0-9_-]+[.]m4a"))return;
            local=null;voice=name;length=voiceFile().length();mime="audio/mp4";setLocal("录音已就绪",true);
        }
    }
    File voiceFile(){return new File(new File(getFilesDir(),"voices"),voice);}
    Bitmap frame(float fraction)throws Exception{
        MediaMetadataRetriever r=new MediaMetadataRetriever();
        try{
            r.setDataSource(this,local);
            long duration=Long.parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            int w=Integer.parseInt(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int h=Integer.parseInt(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            float scale=Math.min(1,1440f/Math.max(w,h));
            Bitmap frame=r.getScaledFrameAtTime((long)(Math.max(0,duration-1)*1000*fraction),MediaMetadataRetriever.OPTION_CLOSEST,Math.round(w*scale),Math.round(h*scale));
            if(frame==null)throw new IOException("无法获取画面，请手动选择参考图");
            return frame;
        }finally{r.release();}
    }
    void framePicker(){
        if(local==null)return;
        task("正在提取视频画面",()->frame(0),first->{
            final Bitmap[] bm={first};LinearLayout box=column();pad(box,14,12);
            ImageView img=put(box,new ImageView(this),236,0);img.setImageBitmap(first);
            SeekBar seek=put(box,new SeekBar(this),54,0);seek.setMax(1000);
            seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
                public void onProgressChanged(SeekBar s,int x,boolean user){}
                public void onStartTrackingTouch(SeekBar s){}
                public void onStopTrackingTouch(SeekBar s){
                    float value=s.getProgress()/1000f;
                    task("提取画面",()->frame(value),next->{bm[0]=next;img.setImageBitmap(next);});
                }
            });
            new AlertDialog.Builder(this).setTitle("拖动后松开，选取参考帧").setView(box)
                .setPositiveButton("使用此帧",(d,k)->crop(bm[0])).setNegativeButton("取消",null).show();
        });
    }
    long startMs,endMs;
    TextView excerpt;
    void chooseTrim(){
        if(local==null)return;
        task("正在读取时长",()->{
            MediaMetadataRetriever r=new MediaMetadataRetriever();
            try{
                r.setDataSource(this,local);
                return Long.parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            }finally{r.release();}
        },duration->{
            if(duration<500){toast("视频不足半秒");return;}
            LinearLayout box=column();pad(box,18,12);
            TextView t=put(box,text("",15,INK,true),WRAP,5);
            SeekBar left=put(box,new SeekBar(this),51,3),right=put(box,new SeekBar(this),51,3);
            int max=(int)Math.min(Integer.MAX_VALUE,duration);left.setMax(max);right.setMax(max);
            left.setProgress((int)startMs);right.setProgress(endMs==0?max:(int)endMs);
            Runnable sync=()->t.setText(String.format(Locale.CHINA,"起点 %.1f 秒   /   终点 %.1f 秒",left.getProgress()/1000d,right.getProgress()/1000d));
            SeekBar.OnSeekBarChangeListener watch=new SeekBar.OnSeekBarChangeListener(){
                public void onStartTrackingTouch(SeekBar s){}
                public void onStopTrackingTouch(SeekBar s){}
                public void onProgressChanged(SeekBar s,int progress,boolean fromUser){sync.run();}
            };
            left.setOnSeekBarChangeListener(watch);right.setOnSeekBarChangeListener(watch);sync.run();
            put(box,text("上方拖动起点，下方拖动终点。保存时从前一个关键帧开始，实际时长可能稍长。支持 H.264 与 AAC。原视频保留。",13,MUTED,false),WRAP,6);
            new AlertDialog.Builder(this).setTitle("截取视频片段").setView(box)
                .setNeutralButton("用原片",(d,k)->{startMs=endMs=0;excerpt.setText("截取视频片段");})
                .setNegativeButton("取消",null).setPositiveButton("选定范围",(d,k)->{
                    if(right.getProgress()-left.getProgress()<500){toast("请选择至少半秒的有效片段");return;}
                    startMs=left.getProgress();endMs=right.getProgress();
                    excerpt.setText(String.format(Locale.CHINA,"已选 %.1f 至 %.1f 秒  ·  调整",startMs/1000d,endMs/1000d));
                }).show();
        });
    }
    void commit(){
        int pos=storage.getSelectedItemPosition();int provider=new int[]{0,Album.BAIDU,Album.DAV,Album.DRIVE,Album.BAIDU,Album.DAV,Album.DRIVE}[pos];
        if(card.photo==null){toast("请选择参考照片或提取一帧视频");return;}
        if(card.quality<50){toast("特征点不足，换一张细节更丰富的照片");return;}
        final String p=path.getText().toString().trim();
        if(pos>=4&&(p.isEmpty()||p.startsWith("/")||p.contains("..")||p.contains(":")||p.length()>1500)){toast("请填写目录内的相对路径");return;}
        boolean upload=pos>0&&pos<4;
        if(keep&&initialKind==0&&upload&&card.media.startsWith("voice:"))audio.setChecked(true);
        if(pos<4&&local==null&&voice.isEmpty()&&!(keep&&initialKind==0)){
            toast("请选择音视频或录制声音");return;
        }
        if(provider!=0&&!CloudFiles.available(this,provider)){
            ask("请先连接网盘","连接成功后返回此页，继续保存。","去连接",()->startActivity(new Intent(this,Cloud.class)));return;
        }
        String n=title.getText().toString().trim();if(n.length()>80){toast("名称请控制在 80 字以内");return;}
        card.title=n.isEmpty()?"照片 "+new java.text.SimpleDateFormat("MM-dd HH:mm",Locale.CHINA).format(new Date()):n;
        card.audio=audio.isChecked();card.cover=!contain.isChecked();
        if(mime.startsWith("audio/")&&!card.audio&&pos<4){toast("此文件只有声音，请选按音频播放");return;}
        if(upload)ask("确认上传？","将向"+(provider==Album.BAIDU?"百度网盘":provider==Album.DAV?"WebDAV":"OneDrive")+"上传"+(endMs>0?"截取后的视频片段":length>0?String.format(Locale.CHINA,"约 %.1f MB",length/1048576.0):"这个文件")+(voice.isEmpty()?"。请保持应用在前台。手机原文件会保留。":"。请保持应用在前台。上传成功后，新录音只保存在网盘。"),"上传",()->finishSave(pos,provider,p));
        else finishSave(pos,provider,p);
    }
    void finishSave(int pos,int provider,String rel){
        task((pos>0&&pos<4)?"上传中，请保持网络连接":"正在校验并保存",()->{
            File clip=pos<4&&local!=null&&endMs>0?Trim.cut(this,local,startMs,endMs):null;
            boolean keepClip=false;
            try{
            String address=card.media,owner="";
            if(provider==0){
                if(clip!=null)address="clip:"+clip.getName();
                else if(local!=null)address=local.toString();
                else if(!voice.isEmpty())address="voice:"+voice;
            }else try(CloudFiles files=new CloudFiles(this,provider,null)){
                owner=files.key;
                if(pos>=4){
                    if(files.size(rel)<=0)throw new IOException("网盘文件为空或无法读取");address=rel;
                }else{
                    files.mkdir(CloudFiles.ROOT);
                    String resolvedMime=mime;
                    if(keep&&initialKind==0&&local==null&&voice.isEmpty()){
                        if(card.media.startsWith("voice:"))resolvedMime="audio/mp4";
                        else if(card.media.startsWith("clip:"))resolvedMime="video/mp4";
                        else if(card.media.startsWith("content:"))resolvedMime=getContentResolver().getType(Uri.parse(card.media));
                    }
                    if(resolvedMime==null||resolvedMime.isEmpty())resolvedMime="application/octet-stream";
                    String ext=android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(resolvedMime);
                    if(clip!=null)ext="mp4";
                    if(!voice.isEmpty()||"audio/mp4".equals(resolvedMime))ext="m4a";
                    if(ext==null||!ext.matches("[a-zA-Z0-9]+"))ext="bin";
                    address=CloudFiles.ROOT+"/"+UUID.randomUUID()+"."+ext;
                    try(InputStream in=clip!=null?new FileInputStream(clip):local!=null?getContentResolver().openInputStream(local):!voice.isEmpty()?new FileInputStream(voiceFile()):BundleIO.local(this,card)){
                        if(in==null)throw new IOException("无法读取原始媒体");files.upload(address,in,clip==null?length:clip.length(),clip==null?resolvedMime:"video/mp4");
                    }
                }
            }
            Album.Card savedCard=Album.Card.parse(card.json(false));savedCard.photo=card.photo;
            savedCard.account=owner;savedCard.kind=provider;savedCard.media=address;
            Album.get(this).save(savedCard);keepClip=provider==0;
            if(provider!=0&&pos<4&&!voice.isEmpty())voiceFile().delete();
            return card.id;
            }finally{if(clip!=null&&!keepClip)clip.delete();}
        },saved->{
            toast(provider==0?"已保存到本机相册":"绑定已保存。换机前请在网盘页备份相册。");
            startActivity(new Intent(this,Scan.class).putExtra("id",saved).putExtra("mode","preview"));finish();
        });
    }
}
