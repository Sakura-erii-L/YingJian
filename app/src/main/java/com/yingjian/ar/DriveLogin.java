package com.yingjian.ar;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

/** Receives the browser's OAuth callback. The state and PKCE verifier are checked in Drive. */
public final class DriveLogin extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) { finish(); return; }
        final android.net.Uri uri = getIntent() == null ? null : getIntent().getData();
        new Thread(() -> {
            String message;
            try { Drive.finishLogin(getApplicationContext(), uri); message = "OneDrive 已连接"; }
            catch (Exception e) { message = e instanceof java.io.IOException ? e.getMessage() : "OneDrive 登录失败，请重试"; }
            final String result = message;
            runOnUiThread(() -> {
                if (isFinishing()) return;
                Toast.makeText(this, result, Toast.LENGTH_LONG).show();
                Intent cloud = new Intent().setClassName(this, "com.yingjian.ar.Cloud")
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                try { startActivity(cloud); } catch (RuntimeException ignored) {}
                finish();
            });
        }, "onedrive-login").start();
    }
}
