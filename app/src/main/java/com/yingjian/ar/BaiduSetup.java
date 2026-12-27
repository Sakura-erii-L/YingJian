package com.yingjian.ar;

import android.app.AlertDialog;
import android.content.*;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.io.*;
import java.util.*;

/** Developer-owned credentials for a private installation. Neither app secret nor refresh token is persisted. */
public final class BaiduSetup extends Screen {
    static final String STORAGE="baidu.v1";
    volatile BaiduAuth waiting;
    volatile int generation;
    EditText appKey, secret, access, directory;
    TextView go;
    static JSONObject session(Context ctx){
        try{return new JSONObject(Vault.read(ctx,STORAGE));}catch(Exception e){return new JSONObject();}
    }
    static boolean connected(Context ctx){
        JSONObject s=session(ctx);return s.has("key")&&s.has("token")&&s.has("root");
    }
    static boolean expired(JSONObject s){
        long until=s.optLong("until");return until>0&&until<System.currentTimeMillis()+30000;
    }
    static void clearData(Context c){
        CloudFiles.clear(CloudFiles.cache(c,Album.BAIDU));
        CloudFiles.clear(Offline.dir(c,Album.BAIDU));
    }
    static void logout(Context c){Vault.write(c,STORAGE,"");clearData(c);}
    private EditText password(String hint){
        EditText e=field(hint);
        e.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        e.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);e.setSaveEnabled(false);return e;
    }
    @Override protected void onCreate(Bundle b){
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        layout("百度网盘授权");
        hint("适用于已有百度网盘开放平台应用的开发者自用。请勿填写网盘登录密码，也不要使用他人的应用密钥。");
        section("1   准备一个专用目录");
        hint("在百度网盘里新建“映笺”文件夹。授权时选择这个目录。换机恢复需要同一个百度账号和目录。");
        directory=field("目录绝对路径，例如 /映笺");directory.setText(session(this).optString("root","/映笺"));
        section("2   通过百度官方页面授权");
        hint("请先为自己的应用登记以下回调地址，确认已经开通相应的目录读写和下载权限。");
        TextView uri=hint(BaiduAuth.REDIRECT);uri.setTextIsSelectable(true);uri.setTextColor(GREEN);
        appKey=field("AppKey");appKey.setText(ui.getString("baiduApp",""));
        secret=password("SecretKey，仅用于本次授权");
        hint("将打开本机浏览器，申请 basic,netdisk 权限。授权结束请回到映笺。切换账号或目录会移除原有的播放缓存和离线副本。");
        go=put(page,primary("打开百度授权页面",this::startLogin),WRAP,14);
        put(page,soft("前往百度网盘开放平台",()->browse("https://pan.baidu.com/union")),WRAP,8);
        section("已有访问令牌");
        hint("仅供自有应用联调。使用已获授权的 access_token 时可跳过上面的密钥输入。该令牌可能拥有比指定目录更广的权限。");
        access=password("access_token");
        put(page,soft("验证令牌并连接",()->{
            String t=access.getText().toString().trim();
            if(t.isEmpty()||t.length()>4096){toast("请填写有效的访问令牌");return;}
            if(waiting!=null||busy){toast("请先结束当前授权");return;}
            access.setText("");verify(t,directory.getText().toString().trim(),0);
        }),WRAP,9);
        hint("本机使用系统密钥库加密保存访问令牌。令牌失效后需再次授权。此功能不会把密钥发送给映笺服务器。");
    }
    void browse(String url){
        try{startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE));}
        catch(Exception e){cancel();toast("无法打开系统浏览器");}
    }
    void cancel(){
        ++generation;BaiduAuth old=waiting;waiting=null;
        if(old!=null)old.close();if(go!=null)go.setText("打开百度授权页面");
    }
    @Override protected void onDestroy(){cancel();super.onDestroy();}
    void startLogin(){
        if(busy)return;
        if(waiting!=null){cancel();toast("授权已取消");return;}
        String key=appKey.getText().toString().trim(),sk=secret.getText().toString().trim();
        String requested=directory.getText().toString().trim();
        if(key.isEmpty()||sk.isEmpty()){toast("请填写自有应用的 AppKey 和 SecretKey");return;}
        ui.edit().putString("baiduApp",key).apply();secret.setText("");
        go.setText("准备授权…");
        final int token=++generation;
        io.execute(()->{
            try(BaiduAuth auth=new BaiduAuth(key,sk)){
                if(generation!=token)return;
                waiting=auth;
                if(generation!=token)return;
                runOnUiThread(()->{if(alive()&&generation==token){go.setText("等待浏览器授权，点此取消");browse(auth.url());}});
                JSONObject response=auth.await();
                runOnUiThread(()->{
                    if(!alive()||generation!=token)return;
                    waiting=null;go.setText("打开百度授权页面");
                    String bearer=response.optString("access_token","");
                    long seconds=response.optLong("expires_in",0);
                    JSONArray paths=response.optJSONArray("authorized_paths");
                    List<String> pathsOk=new ArrayList<>();
                    if(paths!=null)for(int i=0;i<paths.length();i++){
                        String p=paths.optString(i,"").replaceAll("/+$","");
                        if(p.startsWith("/")&&p.length()>1&&!pathsOk.contains(p))pathsOk.add(p);
                    }
                    if(pathsOk.isEmpty()||pathsOk.contains(requested))verify(bearer,requested,seconds);
                    else new AlertDialog.Builder(this).setTitle("选择获授权的目录")
                        .setItems(pathsOk.toArray(new String[0]),(d,i)->{directory.setText(pathsOk.get(i));verify(bearer,pathsOk.get(i),seconds);})
                        .setNegativeButton("取消",null).show();
                });
            }catch(Exception e){
                runOnUiThread(()->{
                    if(alive()&&generation==token){
                        waiting=null;go.setText("打开百度授权页面");
                        new AlertDialog.Builder(this).setTitle("百度授权未完成").setMessage(explain(e)).setPositiveButton("关闭",null).show();
                    }
                });
            }
        });
    }
    void verify(String bearer,String selected,long seconds){
        String root=selected.replaceAll("/+$","");
        if(!root.startsWith("/")||root.length()<2||root.contains("..")||root.contains("//")||root.contains("\\")){
            toast("请指定一个专用子目录，例如 /映笺");return;
        }
        if(bearer.isEmpty()){toast("未取得访问令牌");return;}
        task("正在核对账号与目录",()->{
            String uk=Baidu.account(bearer);
            if(uk.isEmpty()||uk.equals("0"))throw new IOException("无法确认百度网盘账号");
            String key=CloudFiles.hash("baidu\n"+uk+"\n"+root);
            try(Baidu fs=new Baidu(bearer,root,getCacheDir())){fs.check();}
            JSONObject obj=new JSONObject().put("root",root).put("token",bearer).put("key",key)
                .put("until",seconds<=0?0:System.currentTimeMillis()+Math.min(315360000L,seconds)*1000L);
            boolean changed=!key.equals(session(this).optString("key",""));
            Vault.write(this,STORAGE,obj.toString());
            if(changed)clearData(this);
            return root;
        },r->{toast("已连接百度网盘 "+r+"，目录读取正常");setResult(RESULT_OK);finish();});
    }
}
