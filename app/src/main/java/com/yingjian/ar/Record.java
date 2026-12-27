package com.yingjian.ar;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;

/** Records a local AAC voice attachment. The result contains only its file name. */
public class Record extends Activity {
    private static final int CREAM = 0xfff8f8f3, TEAL = 0xff103d36, GOLD = 0xffffdb8f;
    private static final int MUTED = 0xff526960, WHITE = 0xffffffff, PALE = 0xffe6eee7;
    private static final int IDLE = 0, RECORDING = 1, READY = 2, PLAYING = 3, PERMISSION = 7;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private MediaRecorder recorder;
    private MediaPlayer player;
    private AudioManager audio;
    private File voice;
    private int state = IDLE;
    private long started, duration;
    private boolean delivered, focusHeld, requested, saved;
    private TextView heading, detail, clock, hint;
    private Button main, preview, redo;
    private Wave wave;

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        if (change <= AudioManager.AUDIOFOCUS_LOSS_TRANSIENT && state == PLAYING) {
            stopPreview();
            render();
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        getWindow().setStatusBarColor(TEAL);
        getWindow().setNavigationBarColor(CREAM);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        if (b != null) {
            requested = b.getBoolean("requested");
            String name = b.getString("name");
            if (name != null && name.matches("[a-f0-9-]{36}\\.m4a")) {
                File f = new File(new File(getFilesDir(), "voices"), name);
                if (f.isFile() && f.length() > 0) {
                    voice = f; duration = b.getLong("duration"); state = READY;
                }
            }
        }
        buildUi();
        render();
        if (state == IDLE && !requested && !hasPermission()) requestMic();
    }
    private boolean hasPermission() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }
    private void requestMic() {
        requested = true;
        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, PERMISSION);
    }
    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == PERMISSION) {
            render();
            if (!hasPermission()) toast("需要麦克风权限才能录音");
        }
    }

    private int dp(float n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    private GradientDrawable shape(int color, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color); d.setCornerRadius(dp(radius)); return d;
    }
    private TextView label(String text, int size, int color, boolean bold) {
        TextView v = new TextView(this);
        v.setText(text); v.setTextSize(size); v.setTextColor(color);
        if (bold) v.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        return v;
    }
    private void gap(LinearLayout box, int height) {
        View space = new View(this);
        box.addView(space, new LinearLayout.LayoutParams(1, dp(height)));
    }
    private Button button(String text, int color, int textColor) {
        Button b = new Button(this);
        b.setText(text); b.setTextSize(16); b.setAllCaps(false);
        b.setTextColor(textColor); b.setBackground(shape(color, 18));
        b.setMinHeight(dp(56)); b.setPadding(dp(12), dp(10), dp(12), dp(10));
        return b;
    }
    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true); scroll.setBackgroundColor(CREAM);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(16), dp(24), dp(28));
        scroll.addView(root); setContentView(scroll);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView brand = label("映笺  /  声音", 14, TEAL, true);
        bar.addView(brand, new LinearLayout.LayoutParams(0, -2, 1));
        TextView cancel = label("取消", 16, TEAL, true);
        cancel.setGravity(Gravity.CENTER); cancel.setPadding(dp(16), 0, dp(4), 0);
        cancel.setMinHeight(dp(48)); cancel.setOnClickListener(v -> cancelRecording());
        bar.addView(cancel); root.addView(bar);
        gap(root, 28);
        heading = label("录制声音", 30, TEAL, true); root.addView(heading);
        gap(root, 8);
        detail = label("为照片留下声音，录好后可以先试听。", 16, MUTED, false);
        detail.setLineSpacing(dp(3), 1); root.addView(detail);
        gap(root, 24);

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_HORIZONTAL);
        panel.setPadding(dp(20), dp(24), dp(20), dp(24));
        panel.setBackground(shape(PALE, 24));
        root.addView(panel, new LinearLayout.LayoutParams(-1, -2));
        wave = new Wave(this);
        panel.addView(wave, new LinearLayout.LayoutParams(-1, dp(92)));
        gap(panel, 12);
        clock = label("00:00", 36, TEAL, true);
        clock.setGravity(Gravity.CENTER);
        clock.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
        panel.addView(clock);
        gap(panel, 4);
        hint = label("准备就绪", 14, MUTED, false); panel.addView(hint);
        gap(root, 24);
        main = button("开始录音", GOLD, TEAL);
        main.setOnClickListener(v -> {
            if (state == RECORDING) stopRecording();
            else if (state == READY || state == PLAYING) confirm();
            else if (!hasPermission()) {
                if (requested && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                    Intent settings = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName()));
                    startActivity(settings);
                } else requestMic();
            } else startRecording();
        });
        root.addView(main, new LinearLayout.LayoutParams(-1, -2));
        gap(root, 10);
        LinearLayout actions = new LinearLayout(this);
        preview = button("试听", PALE, TEAL);
        redo = button("重新录制", PALE, TEAL);
        preview.setOnClickListener(v -> { if (state == PLAYING) stopPreview(); else startPreview(); render(); });
        redo.setOnClickListener(v -> {
            if (state == PLAYING) stopPreview();
            removeVoice(); state = IDLE; duration = 0; wave.clear(); render();
        });
        actions.addView(preview, new LinearLayout.LayoutParams(0, -2, 1));
        View spacer = new View(this);
        actions.addView(spacer, new LinearLayout.LayoutParams(dp(10), 1));
        actions.addView(redo, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(actions, new LinearLayout.LayoutParams(-1, -2));
    }
    private void render() {
        if (main == null) return;
        boolean ready = state == READY || state == PLAYING;
        heading.setText(ready ? "确认录音" : state == RECORDING ? "正在录音" : "录制声音");
        detail.setText(ready ? "试听满意后，将声音绑定到照片。" : state == RECORDING
            ? "保持应用打开，结束后点击停止。" : "为照片留下声音，录好后可以先试听。");
        main.setText(ready ? "确认使用" : state == RECORDING ? "停止录音" :
            hasPermission() ? "开始录音" : requested && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
                ? "前往设置授权" : "允许麦克风并录音");
        preview.setVisibility(ready ? View.VISIBLE : View.GONE);
        redo.setVisibility(ready ? View.VISIBLE : View.GONE);
        preview.setText(state == PLAYING ? "停止试听" : "试听");
        hint.setText(state == RECORDING ? "正在采集声音" : state == PLAYING ? "正在试听" :
            state == READY ? "录音已保存到本机" : "准备就绪");
        clock.setText(time(state == RECORDING ? 0 : duration));
        wave.invalidate();
    }
    private String time(long ms) {
        long seconds = Math.max(0, ms / 1000);
        return String.format(Locale.getDefault(), "%02d:%02d", seconds / 60, seconds % 60);
    }
    private void toast(String text) { Toast.makeText(this, text, Toast.LENGTH_SHORT).show(); }
    @SuppressWarnings("deprecation")
    private void startRecording() {
        if (!hasPermission() || state != IDLE) return;
        File dir = new File(getFilesDir(), "voices");
        if (!dir.isDirectory() && !dir.mkdirs()) { toast("无法创建录音目录"); return; }
        voice = new File(dir, UUID.randomUUID().toString() + ".m4a");
        try {
            recorder = new MediaRecorder();
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioChannels(1);
            recorder.setAudioSamplingRate(44100);
            recorder.setAudioEncodingBitRate(96000);
            recorder.setOutputFile(voice.getAbsolutePath());
            recorder.setOnErrorListener((r, what, extra) -> handler.post(() -> {
                if (recorder == r && state == RECORDING) {
                    stopRecording();
                    toast("录音中断，请检查麦克风");
                }
            }));
            recorder.prepare();
            recorder.start();
            started = SystemClock.elapsedRealtime();
            duration = 0; state = RECORDING; wave.clear(); render(); handler.post(ticker);
        } catch (Exception e) {
            releaseRecorder(); removeVoice(); state = IDLE; render(); toast("无法启动录音，请检查麦克风");
        }
    }
    private void releaseRecorder() {
        if (recorder != null) {
            try { recorder.release(); } catch (RuntimeException ignored) { }
            recorder = null;
        }
    }
    private void stopRecording() {
        if (state != RECORDING) return;
        handler.removeCallbacks(ticker);
        duration = SystemClock.elapsedRealtime() - started;
        boolean success = false;
        try { recorder.stop(); success = true; } catch (RuntimeException ignored) { }
        finally { releaseRecorder(); }
        if (success && voice != null && voice.length() > 0 && duration >= 300) {
            MediaMetadataRetriever meta = new MediaMetadataRetriever();
            try {
                meta.setDataSource(voice.getAbsolutePath());
                String ms = meta.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (ms != null) duration = Long.parseLong(ms);
            } catch (Exception ignored) {
            } finally { try { meta.release(); } catch (Exception ignored) { } }
            state = READY;
        } else {
            removeVoice(); duration = 0; state = IDLE; wave.clear(); toast("录音太短或保存失败，请重试");
        }
        render();
    }
    @SuppressWarnings("deprecation")
    private void startPreview() {
        if (state != READY || voice == null) return;
        try {
            int focus = audio == null ? AudioManager.AUDIOFOCUS_REQUEST_GRANTED :
                audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT);
            if (focus != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { toast("音频正在被其他应用使用"); return; }
            focusHeld = audio != null;
            player = new MediaPlayer();
            player.setDataSource(voice.getAbsolutePath());
            player.setOnCompletionListener(p -> { if (player == p) { stopPreview(); render(); } });
            player.setOnErrorListener((p, what, extra) -> {
                if (player == p) { stopPreview(); render(); toast("无法播放录音"); } return true;
            });
            player.prepare(); player.start(); state = PLAYING; render(); handler.post(ticker);
        } catch (Exception e) {
            stopPreview(); render(); toast("无法播放录音");
        }
    }
    @SuppressWarnings("deprecation")
    private void stopPreview() {
        handler.removeCallbacks(ticker);
        if (player != null) {
            try { player.release(); } catch (RuntimeException ignored) { }
            player = null;
        }
        if (focusHeld && audio != null) audio.abandonAudioFocus(focusListener);
        focusHeld = false;
        if (state == PLAYING) state = READY;
    }
    private final Runnable ticker = new Runnable() {
        public void run() {
            if (state == RECORDING && recorder != null) {
                clock.setText(time(SystemClock.elapsedRealtime() - started));
                try { wave.push(recorder.getMaxAmplitude()); } catch (RuntimeException ignored) { }
            } else if (state == PLAYING && player != null) {
                try { clock.setText(time(player.getCurrentPosition())); } catch (RuntimeException ignored) { }
            } else return;
            handler.postDelayed(this, 100);
        }
    };
    private void removeVoice() {
        if (voice != null) { if (voice.exists()) voice.delete(); voice = null; }
    }
    private void confirm() {
        if (state == PLAYING) stopPreview();
        if (state != READY || voice == null || !voice.isFile()) { toast("录音文件不存在"); return; }
        delivered = true;
        setResult(RESULT_OK, new Intent().putExtra("voice", voice.getName()));
        finish();
    }
    private void cancelRecording() {
        handler.removeCallbacks(ticker);
        if (state == RECORDING) {
            try { recorder.stop(); } catch (RuntimeException ignored) { }
            releaseRecorder(); state = IDLE;
        }
        stopPreview(); removeVoice();
        setResult(RESULT_CANCELED); finish();
    }
    @Override public void onBackPressed() { cancelRecording(); }
    @Override protected void onStop() {
        if (state == RECORDING) stopRecording();
        if (state == PLAYING) { stopPreview(); render(); }
        handler.removeCallbacks(ticker);
        super.onStop();
    }
    @Override protected void onSaveInstanceState(Bundle b) {
        super.onSaveInstanceState(b);
        b.putBoolean("requested", requested);
        if (state == READY || state == PLAYING) {
            b.putString("name", voice == null ? null : voice.getName());
            b.putLong("duration", duration);
            saved = true;
        }
    }
    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        releaseRecorder(); stopPreview();
        if (!delivered && !(isChangingConfigurations() && saved)) removeVoice();
        super.onDestroy();
    }

    private static class Wave extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float[] levels = new float[29];
        Wave(Context context) { super(context); clear(); }
        void clear() { Arrays.fill(levels, 0); invalidate(); }
        void push(int amplitude) {
            System.arraycopy(levels, 1, levels, 0, levels.length - 1);
            levels[levels.length - 1] = Math.min(1f, (float)Math.sqrt(amplitude / 32767.0));
            invalidate();
        }
        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            float width = getWidth(), height = getHeight(), step = width / levels.length;
            float density = getResources().getDisplayMetrics().density;
            paint.setColor(TEAL);
            for (int i = 0; i < levels.length; i++) {
                float idle = (float)(.13 + .11 * Math.pow(Math.sin(i * .66), 2));
                float bar = height * Math.max(idle, levels[i] * .92f);
                float x = (i + .5f) * step, half = Math.min(2.3f * density, step * .28f);
                c.drawRoundRect(x-half, (height-bar)/2, x+half, (height+bar)/2, half, half, paint);
            }
        }
    }
}
