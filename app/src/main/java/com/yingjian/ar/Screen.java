package com.yingjian.ar;

import android.app.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import android.content.*;
import java.util.concurrent.*;
import java.io.*;

abstract class Screen extends Activity {
    static final int BG=0xfff8f8f3,INK=0xff153c35,GREEN=0xff096452,PALE=0xffe3efe9,
            MUTED=0xff526b63,GOLD=0xffffdb97,WHITE=Color.WHITE,RED=0xffa3482b;
    static final int MATCH=-1,WRAP=-2;
    LinearLayout page;
    final ExecutorService io=Executors.newSingleThreadExecutor();
    android.content.SharedPreferences ui;
    int dp(float px){return Math.round(px*getResources().getDisplayMetrics().density);}
    void pad(View v,int h,int t){v.setPadding(dp(h),dp(t),dp(h),dp(t));}
    void toast(String s){Toast.makeText(this,s,Toast.LENGTH_LONG).show();}
    boolean alive(){return !isFinishing()&&!isDestroyed();}
    @Override protected void onCreate(Bundle b){super.onCreate(b);ui=getSharedPreferences("ui",0);}
    @Override protected void onDestroy(){io.shutdown();super.onDestroy();}
    void root(View v,boolean dark){
        int color=dark?INK:BG;
        getWindow().setStatusBarColor(color);getWindow().setNavigationBarColor(color);
        getWindow().getDecorView().setSystemUiVisibility(dark?0:View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR|View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        FrameLayout outer=new FrameLayout(this);outer.setBackgroundColor(color);
        if(Build.VERSION.SDK_INT>=35)outer.setOnApplyWindowInsetsListener((a,b)->{
            android.graphics.Insets i=b.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout()|WindowInsets.Type.ime());
            a.setPadding(i.left,i.top,i.right,i.bottom);return WindowInsets.CONSUMED;});
        outer.addView(v,new FrameLayout.LayoutParams(MATCH,MATCH));setContentView(outer);
    }
    LinearLayout column(){LinearLayout l=new LinearLayout(this);l.setOrientation(LinearLayout.VERTICAL);return l;}
    LinearLayout row(){LinearLayout l=new LinearLayout(this);l.setGravity(Gravity.CENTER_VERTICAL);return l;}
    <T extends View>T put(LinearLayout p,T v,int height,int top){
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(MATCH,height>0?dp(height):height);lp.topMargin=dp(top);p.addView(v,lp);return v;
    }
    void flex(LinearLayout r,View v,int margin){LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,WRAP,1);lp.leftMargin=dp(margin);r.addView(v,lp);}
    GradientDrawable bg(int color,int radius){GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(radius));return d;}
    TextView text(String s,int size,int color,boolean bold){
        TextView t=new TextView(this);t.setTextColor(color);t.setText(s);t.setTextSize(size);
        t.setTypeface(Typeface.create("sans-serif",bold?Typeface.BOLD:Typeface.NORMAL));t.setLineSpacing(dp(2),1.0f);return t;
    }
    TextView button(String title,int color,int fg,Runnable action){
        TextView t=text(title,15,fg,true);t.setGravity(Gravity.CENTER);pad(t,12,9);t.setMinHeight(dp(48));t.setFocusable(true);
        t.setBackground(new RippleDrawable(android.content.res.ColorStateList.valueOf(0x30000000),bg(color,14),null));
        t.setOnClickListener(v->action.run());return t;
    }
    TextView primary(String s,Runnable a){return button(s,GREEN,WHITE,a);}
    TextView soft(String s,Runnable a){return button(s,PALE,GREEN,a);}
    void pair(LinearLayout box,View a,View b,int top){LinearLayout r=put(box,row(),WRAP,top);flex(r,a,0);flex(r,b,9);}
    TextView section(String title){return put(page,text(title,17,INK,true),WRAP,21);}
    TextView hint(String value){return put(page,text(value,13,MUTED,false),WRAP,7);}
    EditText field(String label){
        EditText t=new EditText(this);t.setHint(label);t.setTextSize(15);t.setSingleLine();t.setTextColor(INK);t.setHintTextColor(MUTED);
        t.setBackground(bg(WHITE,12));pad(t,13,11);t.setMinHeight(dp(50));return put(page,t,WRAP,9);
    }
    void layout(String title){
        ScrollView s=new ScrollView(this);s.setFillViewport(true);page=column();page.setPadding(dp(20),dp(15),dp(20),dp(40));s.addView(page);root(s,false);
        LinearLayout bar=put(page,row(),WRAP,0);
        if(title!=null){
            bar.addView(soft("‹  返回",this::onBackPressed));
            TextView tx=text(title,20,INK,true);tx.setGravity(Gravity.END);flex(bar,tx,8);
        }else{
            TextView n=text("映笺",26,INK,true);n.setLetterSpacing(.1f);flex(bar,n,0);
            bar.addView(soft("我的网盘",()->startActivity(new Intent(this,Cloud.class))));
        }
    }
    void ask(String title,String body,String ok,Runnable yes){
        new AlertDialog.Builder(this).setTitle(title).setMessage(body).setPositiveButton(ok,(d,w)->yes.run()).setNegativeButton("取消",null).show();
    }
    interface Work<T>{T run()throws Exception;}
    interface Done<T>{void accept(T t);}
    static String explain(Throwable e){
        if(e instanceof SecurityException)return "读取权限已失效，请重新选择文件或授权";
        if(e instanceof FileNotFoundException)return "找不到文件，请检查是否被移动或删除";
        String s=e.getMessage();
        if(s!=null&&s.length()<200&&s.matches("(?s).*[一-龥].*"))return s;
        return "操作失败，请检查文件格式、空间和网络后重试";
    }
    boolean busy;
    <T>void task(String title,Work<T> work,Done<T> done){
        if(busy)return;busy=true;
        LinearLayout l=row();pad(l,24,25);l.addView(new ProgressBar(this),dp(32),dp(32));
        flex(l,text(title,15,INK,true),15);
        AlertDialog progress=new AlertDialog.Builder(this).setView(l).setCancelable(false).show();
        io.execute(()->{
            try{
                T v=work.run();runOnUiThread(()->{busy=false;if(alive()){progress.dismiss();done.accept(v);}});
            }catch(Exception|LinkageError e){
                runOnUiThread(()->{busy=false;if(alive()){progress.dismiss();new AlertDialog.Builder(this).setTitle("未能完成").setMessage(explain(e)).setPositiveButton("知道了",null).show();}});
            }
        });
    }
    void choose(String[] types,int code){
        Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(types.length==1?types[0]:"*/*").putExtra(Intent.EXTRA_MIME_TYPES,types)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try{startActivityForResult(i,code);}catch(Exception e){toast("设备没有可用的系统文件选择器");}
    }
}
