package com.yingjian.ar;

import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.*;
import java.io.IOException;
import java.util.ArrayList;
import org.json.JSONObject;

/** Storage setup and explicit backup controls. */
public final class Cloud extends Screen {
    private EditText url, user, password, client;
    private JSONObject saved;

    @Override protected void onCreate(Bundle b) { super.onCreate(b); }
    @Override protected void onResume() { super.onResume(); render(); }

    private void render() {
        saved = CloudFiles.settings(this);
        layout("网盘与备份");
        hint("媒体保存在你的网盘。连接信息由手机系统密钥库加密保存，扫描时按需读取。");

        section("01  百度网盘");
        JSONObject baiduSession=BaiduSetup.session(this);
        boolean baiduConnected=BaiduSetup.connected(this);
        hint(baiduConnected?(BaiduSetup.expired(baiduSession)?"授权可能已过期，请重新连接":"已连接 · "+baiduSession.optString("root")):
            "官方直连需要已获准接入的开放平台应用。连接后可上传、选择已有媒体并备份相册。");
        put(page,primary(baiduConnected?"重新授权或更换目录":"连接百度网盘",()->startActivity(new Intent(this,BaiduSetup.class))),WRAP,11);
        if(baiduConnected){
            pair(page,soft("测试读写",this::checkBaidu),soft("断开账号",()->ask("断开百度网盘？","会移除本机授权、播放缓存和离线副本。网盘原件及相册记录保留。","断开",()->{
                try{BaiduSetup.logout(this);render();toast("已断开百度网盘");}catch(Exception e){toast(explain(e));}
            })),9);
        }
        hint("普通账号也可手动备份。在本机照片的“更多”中导出 ZIP，分享给百度网盘。换机后下载 ZIP，再从这里导入。此方式需在手机上保存媒体。");
        put(page,soft("导入从百度网盘下载的 ZIP",()->choose(new String[]{"application/zip","application/x-zip-compressed","application/octet-stream"},BundleIO.IMPORT)),WRAP,9);
        section("02  云端恢复清单");
        hint("备份包含当前网盘账号的照片参考图和绑定信息。媒体仍保存在网盘。本机照片、示例和临时缓存不会进入备份。");
        pair(page, soft("备份到网盘", () -> selectBackup(false)),soft("从网盘恢复", () -> selectBackup(true)), 10);
        section("03  WebDAV");
        hint(saved.has("url") ? "已连接 WebDAV · 可重新测试或更换账号" : "尚未连接 · 使用支持 HTTPS 的 WebDAV 服务");
        put(page, soft("填入坚果云地址", () -> {
            url.setText("https://dav.jianguoyun.com/dav/");
            password.setText("");
            toast("请使用坚果云第三方应用密码，并按需填写专用目录");
        }), WRAP, 10);
        hint("请先在网盘建立专用目录，再填写该目录的 HTTPS 地址。坚果云可在账户安全选项中生成应用密码。");
        url = field("HTTPS 网盘目录地址");
        url.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        url.setText(saved.optString("url", ""));
        user = field("网盘账号");
        user.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        user.setText(saved.optString("user", ""));
        password = field(saved.has("url") ? "应用密码，留空可重用当前账号密码" : "应用密码");
        password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        hint("测试会在所选目录写入一个随机小文件，检查分段读取后删除。更改地址或账号后会清除原账号的缓存和离线副本。");
        put(page, primary("测试并保存 WebDAV", this::testDav), WRAP, 12);
        if (saved.has("url")) put(page, soft("断开 WebDAV", () ->
            ask("断开 WebDAV？", "将清除本机保存的连接和该网盘的缓存与离线副本。网盘文件及相册记录会保留。", "断开", () -> {
                try {
                    Vault.write(this, "dav", "");
                    CloudFiles.clear(CloudFiles.cache(this, Album.DAV));
                    CloudFiles.clear(Offline.dir(this,Album.DAV));
                    render(); toast("已断开 WebDAV");
                } catch (Exception e) { toast(explain(e)); }
            })), WRAP, 8);

        section("04  OneDrive");
        boolean connected = Drive.connected(this);
        hint(connected ? "已连接 OneDrive · 仅访问应用文件夹" : "尚未连接 · 使用 Microsoft 个人账号");
        if (connected) {
            put(page, soft("断开 OneDrive", () ->
                ask("断开 OneDrive？", "本机登录授权和该网盘的缓存与离线副本将被清除。云端文件会保留。", "断开", () -> {
                    try {
                        Drive.logout(this);
                        CloudFiles.clear(CloudFiles.cache(this, Album.DRIVE));
                    CloudFiles.clear(Offline.dir(this,Album.DRIVE));
                        render(); toast("已断开 OneDrive");
                    } catch (Exception e) { toast(explain(e)); }
                })), WRAP, 9);
        } else {
            hint("注册步骤\n1. 在 Microsoft Entra 管理中心注册应用，选择支持个人 Microsoft 账号。\n2. 在“身份验证”添加“移动和桌面应用程序”，自定义重定向 URI 为 io.yingjian.ar://oauth。\n3. 添加 Microsoft Graph 委托权限 Files.ReadWrite.AppFolder，复制应用程序（客户端）ID。无需创建客户端密码。");
            client = field("Microsoft 应用程序（客户端）ID");
            client.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
            client.setText(ui.getString("driveClient", ""));
            put(page, primary("通过 Microsoft 登录", () -> {
                String id = client.getText().toString().trim();
                ui.edit().putString("driveClient", id).apply();
                Drive.login(this, id);
            }), WRAP, 10);
            hint("登录会打开系统浏览器，授权仅限应用文件夹及离线续期。");
        }

        section("05  播放缓存");
        long bytes = CloudFiles.bytes(CloudFiles.cache(this,Album.BAIDU))+CloudFiles.bytes(CloudFiles.cache(this, Album.DAV)) +
            CloudFiles.bytes(CloudFiles.cache(this, Album.DRIVE));
        int mb = ui.getInt("mb", 200);
        hint("当前占用 " + formatBytes(bytes) + "，每个网盘缓存上限 " + mb + " MB。");
        long pins=CloudFiles.bytes(Offline.dir(this,Album.BAIDU))+CloudFiles.bytes(Offline.dir(this,Album.DAV))+CloudFiles.bytes(Offline.dir(this,Album.DRIVE));
        hint("另有离线副本 " + formatBytes(pins) + "。在照片的“更多”中下载或移除。");
        pair(page, soft("调整上限", this::budget), soft("清理缓存", () ->
            ask("清理播放缓存？", "只删除本机临时媒体缓存。离线副本、相册记录和网盘文件保留。", "清理", () -> {
                CloudFiles.clear(CloudFiles.cache(this, Album.BAIDU));
                CloudFiles.clear(CloudFiles.cache(this, Album.DAV));
                CloudFiles.clear(CloudFiles.cache(this, Album.DRIVE));
                render(); toast("播放缓存已清理");
            })), 10);
    }

    @Override protected void onActivityResult(int code,int result,Intent data){
        super.onActivityResult(code,result,data);
        if(code==BundleIO.IMPORT&&result==RESULT_OK&&data!=null&&data.getData()!=null){
            ask("导入一张照片？","将把相片和媒体解包到本机，并作为新照片加入相册。仅选择自己信任的映笺备份包。","导入",()->
                task("正在导入照片",()->BundleIO.read(this,data.getData()),t->{toast("已导入 "+t);finish();}));
        }
    }
    void checkBaidu(){
        ask("测试百度网盘读写？","将在授权目录的 YingJian-v1 中上传并回读一个小型校验文件 connection.json。文件保留在目录中，后续测试会更新它。","开始测试",()->
            task("正在测试上传与下载",()->{
                try(CloudFiles f=new CloudFiles(this,Album.BAIDU,null)){
                    f.mkdir(CloudFiles.ROOT);
                    f.writeJson(CloudFiles.ROOT+"/connection.json", CloudFiles.jsonBytes(new JSONObject().put("test",java.util.UUID.randomUUID().toString())));
                    return true;
                }
            },ok->toast("百度网盘上传和下载校验通过")));
    }
    private void testDav() {
        final String address = url.getText().toString().trim();
        final String name = user.getText().toString().trim();
        String supplied = password.getText().toString();
        boolean same = address.equals(saved.optString("url", "")) && name.equals(saved.optString("user", ""));
        if (supplied.isEmpty() && same) supplied = saved.optString("password", "");
        final String secret = supplied;
        if (address.isEmpty() || name.isEmpty() || secret.isEmpty()) {
            toast("请填写 HTTPS 地址、账号和应用密码"); return;
        }
        task("正在测试 WebDAV", () -> {
            try (Dav d = new Dav(address, name, secret)) {
                String result = d.check();
                if (result.startsWith("目录可读写") || result.startsWith("目录可写")) {
                    String data = new JSONObject().put("url", address).put("user", name)
                        .put("password", secret).toString();
                    Vault.write(getApplicationContext(), "dav", data);
                    if (!same) {
                        CloudFiles.clear(CloudFiles.cache(getApplicationContext(), Album.DAV));
                        CloudFiles.clear(Offline.dir(this, Album.DAV));
                    }
                    return result + "\n连接信息已加密保存。";
                }
                return result + "\n未保存连接，请检查写入权限。";
            }
        }, result -> {
            render();
            new AlertDialog.Builder(this).setTitle("WebDAV 测试结果").setMessage(result)
                .setPositiveButton("完成", null).show();
        });
    }

    private static String formatBytes(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024*1024) return String.format(java.util.Locale.getDefault(), "%.1f KB", n / 1024.0);
        return String.format(java.util.Locale.getDefault(), "%.1f MB", n / (1024.0*1024));
    }

    private void budget() {
        final int[] values = {50, 200, 500};
        int current = ui.getInt("mb", 200), index = 1;
        for (int i=0;i<values.length;i++) if (values[i] == current) index=i;
        new AlertDialog.Builder(this).setTitle("每个网盘的缓存上限")
            .setSingleChoiceItems(new String[]{"50 MB", "200 MB", "500 MB"}, index, (dialog, which) -> {
                ui.edit().putInt("mb", values[which]).apply();
                dialog.dismiss(); render();
            }).setNegativeButton("取消", null).show();
    }

    private void selectBackup(boolean restore) {
        ArrayList<Integer> kinds = new ArrayList<>();
        ArrayList<String> names = new ArrayList<>();
        if (BaiduSetup.connected(this)) { kinds.add(Album.BAIDU); names.add("百度网盘"); }
        if (CloudFiles.available(this, Album.DAV)) { kinds.add(Album.DAV); names.add("WebDAV"); }
        if (CloudFiles.available(this, Album.DRIVE)) { kinds.add(Album.DRIVE); names.add("OneDrive"); }
        if (kinds.isEmpty()) { toast("请先连接一个网盘"); return; }
        new AlertDialog.Builder(this).setTitle(restore ? "选择恢复网盘" : "选择备份网盘")
            .setItems(names.toArray(new String[0]), (dialog, which) -> {
                int kind = kinds.get(which);
                String body = restore
                    ? "从此账号的最新清单合并照片参考图和绑定信息。已有同 ID 的本机记录会保留。媒体仍从网盘读取。"
                    : "将当前账号的照片参考图和绑定信息发布到网盘，并更新最新清单。请确保只有一台设备编辑和发布此清单，以免覆盖其他设备的更新。";
                ask(restore ? "恢复清单？" : "发布备份？", body, restore ? "恢复" : "发布", () ->
                    task(restore ? "正在恢复清单" : "正在备份清单", () -> {
                        try (CloudFiles cloud = new CloudFiles(getApplicationContext(), kind, null)) {
                            return restore ? cloud.restore() : cloud.backup();
                        }
                    }, count -> {
                        render();
                        new AlertDialog.Builder(this).setTitle(restore ? "恢复完成" : "备份完成")
                            .setMessage((restore ? "新增 " : "已备份 ") + count + " 张照片。")
                            .setPositiveButton("完成", null).show();
                    }));
            }).setNegativeButton("取消", null).show();
    }
}
