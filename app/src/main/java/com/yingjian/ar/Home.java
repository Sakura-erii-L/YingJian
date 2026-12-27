package com.yingjian.ar;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.view.*;
import android.widget.*;
import android.os.Bundle;
import android.net.Uri;
import java.util.*;
import java.io.*;

public final class Home extends Screen {
    static final int SHOT=41,EXPORT=42;
    String exportId;
    LinearLayout list;
    TextView count;
    List<String> ids;
    int shown;
    String query="";
    @Override protected void onCreate(Bundle b){
        super.onCreate(b);
        if(b!=null)exportId=b.getString("export");
        layout(null);
        LinearLayout hero=put(page,column(),WRAP,16);hero.setBackground(bg(INK,22));pad(hero,18,19);
        TextView label=put(hero,text("纸上影像    /    PHOTO  AR",11,0xffb9dcd0,true),WRAP,0);label.setLetterSpacing(.07f);
        put(hero,text("对准照片，让回忆重现",21,WHITE,true),WRAP,7);
        put(hero,text("视频贴合照片播放，也能听到录下的声音。",13,0xffd6e9e0,false),WRAP,5);
        put(hero,button("打开相机扫描",GOLD,INK,()->scan(null,null,null)),WRAP,17);
        pair(page,primary("＋  制作照片",()->edit(null)),soft("从实拍图识别",()->choose(new String[]{"image/*"},SHOT)),12);
        LinearLayout bar=put(page,row(),WRAP,21);
        flex(bar,text("我的照片",19,INK,true),0);
        count=text("",13,MUTED,false);bar.addView(count);
        EditText search=field("按照片名称查找");
        search.addTextChangedListener(new android.text.TextWatcher(){
            public void beforeTextChanged(CharSequence s,int st,int n,int a){}
            public void onTextChanged(CharSequence s,int st,int n,int a){query=s.toString().trim().toLowerCase(Locale.ROOT);if(list!=null)reload();}
            public void afterTextChanged(android.text.Editable s){}
        });
        list=put(page,column(),WRAP,1);
        hint("自动扫描使用最近 32 张，较早的照片可从列表中单独扫描。摄像头画面仅在手机内处理。");
        put(page,button("使用帮助与版本信息",BG,MUTED,this::help),WRAP,12);
    }
    @Override protected void onSaveInstanceState(Bundle b){super.onSaveInstanceState(b);b.putString("export",exportId);}
    @Override protected void onResume(){super.onResume();reload();}
    void reload(){
        list.removeAllViews();ids=Album.get(this).ids();shown=0;
        count.setText(ids.size()+" 张");more();
    }
    void more(){
        int n=0;
        while(shown<ids.size()&&n<10){
            String id=ids.get(shown++);Album.Card d=Album.get(this).find(id);
            if(d==null||!d.title.toLowerCase(Locale.ROOT).contains(query))continue;n++;
            LinearLayout card=put(list,column(),WRAP,12);card.setBackground(bg(WHITE,18));pad(card,13,13);
            LinearLayout r=put(card,row(),WRAP,0);
            ImageView thumb=new ImageView(this);thumb.setImageBitmap(d.image(256));thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumb.setBackground(bg(PALE,10));thumb.setClipToOutline(true);thumb.setContentDescription(d.title);
            r.addView(thumb,dp(100),dp(76));
            LinearLayout detail=column();flex(r,detail,13);
            TextView name=put(detail,text(d.title,17,INK,true),WRAP,0);
            name.setMaxLines(2);name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            put(detail,text(d.label()+"   ·   "+(d.audio?"音频":"视频")+(Offline.exists(this,d)?"  · 离线":""),13,MUTED,false),WRAP,4);
            r.setOnClickListener(v->actions(d));
            boolean demo=d.kind==Album.SAMPLE;
            if(demo)put(card,text("没有实体照片时，可用内置斜拍图测试识别与播放。",13,MUTED,false),WRAP,10);
            LinearLayout buttons=put(card,row(),WRAP,11);
            flex(buttons,soft(demo?"试播示例":"预览",()->scan(id,demo?"demo":"preview",null)),0);
            flex(buttons,soft("单张扫描",()->scan(id,null,null)),7);
            TextView more=button("更多",BG,INK,()->actions(d));
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(WRAP,WRAP);lp.leftMargin=dp(7);buttons.addView(more,lp);
        }
        if(shown<ids.size()){
            TextView b=put(list,soft("加载更多",()->{}),WRAP,9);b.setOnClickListener(v->{list.removeView(b);more();});
        }
        if(list.getChildCount()==0)put(list,text("没有匹配的照片",14,MUTED,false),WRAP,20);
    }
    void edit(String id){startActivity(new Intent(this,Edit.class).putExtra("id",id));}
    void scan(String id,String mode,Uri shot){
        Intent i=new Intent(this,Scan.class).putExtra("id",id).putExtra("mode",mode);
        if(shot!=null)i.setData(shot).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(i);
    }
    void actions(Album.Card d){
        boolean sample=d.kind==Album.SAMPLE;
        String[] items=sample?new String[]{"导出示例参考图","从实拍图单独识别"}:
                Offline.cloud(d)?new String[]{"编辑或更换媒体","导出参考图","从实拍图单独识别","解除绑定",
                    Offline.exists(this,d)?"移除离线副本":"下载供离线播放"}:
                new String[]{"编辑或更换媒体","导出参考图","从实拍图单独识别","解除绑定","导出 ZIP 至百度网盘"};
        new AlertDialog.Builder(this).setTitle(d.title).setItems(items,(z,k)->{
            int which=sample?k+1:k;
            if(which==0)edit(d.id);
            if(which==1){
                exportId=d.id;
                Intent i=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/jpeg").putExtra(Intent.EXTRA_TITLE,"映笺-"+d.title+".jpg");
                try{startActivityForResult(i,EXPORT);}catch(Exception e){toast("无法打开文件选择器");}
            }
            if(which==2){exportId=d.id;choose(new String[]{"image/*"},43);}
            if(which==3)ask("解除这张照片的绑定？","移除本机记录及此条目的离线副本。原照片、音视频及网盘备份会保留。","解除绑定",()->{
                Album.get(this).remove(d.id);Offline.forget(this,d);reload();
            });
            if(which==4&&d.kind==Album.LOCAL){
                ask("导出完整备份？","将参考图、名称和音视频打包为未加密的 ZIP，单个媒体最大 500 MB。保存后可以选择百度网盘客户端上传。","选择保存位置",()->{
                    exportId=d.id;
                    Intent i=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/zip").putExtra(Intent.EXTRA_TITLE,"映笺-"+d.id.substring(0,8)+".zip");
                    try{startActivityForResult(i,BundleIO.EXPORT);}catch(Exception e){toast("无法打开文件选择器");}
                });
                return;
            }
            if(which==4){
                if(Offline.exists(this,d))ask("移除离线副本？","网盘原件保留。下次播放会从网盘重新读取。","移除",()->{
                    Offline.forget(this,d);reload();toast(Offline.exists(this,d)?"移除失败":"离线副本已移除");
                });
                else ask("下载到本机？","完整文件会占用额外空间，最多 500 MB。离线副本优先播放，不会自动更新。断开账号会移除副本。","下载",()->
                    task("正在下载，请保持应用在前台",()->Offline.download(this,d),n->{reload();toast("已可离线播放");}));
            }
        }).show();
    }
    @Override protected void onActivityResult(int code,int result,Intent data){
        super.onActivityResult(code,result,data);if(result!=RESULT_OK||data==null||data.getData()==null)return;
        Uri u=data.getData();
        if(code==SHOT||code==43)scan(code==43?exportId:null,"shot",u);
        if(code==BundleIO.EXPORT){
            final String pending=exportId;
            task("正在写入照片和媒体",()->{BundleIO.write(this,Album.get(this).find(pending),u);return true;},ok->
                ask("ZIP 已保存","在系统分享菜单中选择百度网盘，或稍后用网盘客户端手动上传这个 ZIP。","选择分享应用",()->{
                    Intent send=new Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM,u);
                    send.setClipData(ClipData.newRawUri("映笺备份",u));send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    try{startActivity(Intent.createChooser(send,"选择百度网盘上传"));}catch(Exception e){toast("请在百度网盘客户端中选择刚保存的 ZIP");}
                }));
        }
        if(code==EXPORT)task("正在导出参考图",()->{
            try(OutputStream out=getContentResolver().openOutputStream(u,"wt")){
                if(out==null)throw new IOException("无法写入文件");out.write(Album.get(this).find(exportId).photo);return true;
            }
        },ok->toast("已导出参考图"));
    }
    void help(){
        new AlertDialog.Builder(this).setTitle("映笺   0.2.1  ·  个人测试版")
        .setMessage("首次使用可点“试播示例”。用另一台设备打开导出的示例图，再用本机扫描。\n\n制作时选择打印后的实际图案，裁掉白边，绑定本地视频、语音，或上传到网盘。尽量把照片铺平，避开反光。点扫描页右上角的标题可以查看匹配点、锁定及首帧耗时。\n\n本机文件通过系统授权读取，移动、删除原文件后需重新绑定。上传网盘后，请在“我的网盘”中另行备份相册。百度网盘可通过开放平台授权，个人账号也可用本机照片的“更多”导出 ZIP，再自行上传。\n\n解除绑定不会删除媒体。个人相册仅供已授权的设备读取。")
        .setPositiveButton("知道了",null).setNeutralButton("开源许可",(d,w)->{
            try{new AlertDialog.Builder(this).setTitle("开源许可").setMessage(new String(Album.asset(this,"NOTICE.txt"),"UTF-8")+"\n"+new String(Album.asset(this,"Apache-2.0.txt"),"UTF-8")).setPositiveButton("关闭",null).show();}catch(Exception ignored){}
        }).show();
    }
}
