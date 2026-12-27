package com.yingjian.ar;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.GLUtils;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Surface;
import android.view.WindowManager;
import android.widget.FrameLayout;

import org.opencv.core.Core;
import org.opencv.core.Mat;
import org.opencv.imgproc.Imgproc;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/** Camera2 preview and perspective-correct video compositor. All public methods run on the UI thread. */
public final class ArView extends FrameLayout {
    public interface Listener {
        /** Called on a single worker thread. The Mat is valid only during this call. */
        void onFrame(Mat uprightGray, long elapsedMs);
        /** Called on the UI thread whenever a new video output surface is available. */
        void onVideoSurface(Surface surface);
        void onCameraError(String message);
    }

    private static final String TAG = "ArView";
    private final Activity host;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final PreviewGL gl;
    private final Compositor compositor;
    private final VideoPlane movie;
    private volatile boolean disposed;
    private volatile boolean stillMode;
    private Bitmap stillBitmap;
    private boolean started;
    private int displayDegrees;
    private SurfaceBundle uiSurfaces;
    private HandlerThread cameraThread, frameThread;
    private Handler cameraHandler, frameHandler;

    // Accessed on cameraHandler only.
    private SurfaceBundle desiredSurfaces;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader reader;
    private boolean opening;
    private int generation;
    private boolean cameraFinished;

    private volatile float frameAspect = 3f / 4f;


    public ArView(Activity host, Listener listener) {
        super(host);
        this.host = host;
        this.listener = listener;
        gl = new PreviewGL(host);
        compositor = new Compositor();
        gl.setEGLContextClientVersion(2);
        gl.setRenderer(compositor);
        gl.setRenderMode(GLSurfaceView.RENDERMODE_WHEN_DIRTY);
        addView(gl, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        movie = new VideoPlane(host,listener);
        addView(movie,new LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.MATCH_PARENT));
    }

    private final class PreviewGL extends GLSurfaceView {
        PreviewGL(Context context) { super(context); }
    }

    /** Start after camera permission has been granted. OpenCV must already be initialized. */
    public void start() {
        if (started || disposed) return;
        started = true;
        WindowManager wm = (WindowManager) host.getSystemService(Context.WINDOW_SERVICE);
        int rotation = wm.getDefaultDisplay().getRotation();
        displayDegrees = rotation * 90;
        cameraThread = new HandlerThread("AR-Camera");
        frameThread = new HandlerThread("AR-Frames");
        cameraThread.start();
        frameThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
        frameHandler = new Handler(frameThread.getLooper());
        if (uiSurfaces != null) {
            SurfaceBundle b = uiSurfaces;
            cameraHandler.post(() -> replaceSurfaces(b));
        }
    }

    /** Start with an upright bitmap in place of the camera. The caller keeps ownership. */
    public void startStill(Bitmap bitmap) {
        if (started || disposed) return;
        if (bitmap == null || bitmap.isRecycled() || bitmap.getWidth() < 1 || bitmap.getHeight() < 1)
            throw new IllegalArgumentException("A valid bitmap is required");
        stillBitmap = bitmap.copy(Bitmap.Config.ARGB_8888, false);
        if (stillBitmap == null) throw new IllegalArgumentException("Unable to copy bitmap");
        frameAspect = (float)stillBitmap.getWidth() / stillBitmap.getHeight();
        stillMode = true;
        started = true;
        gl.requestRender();
    }

    /** Permanently release this view. Create a new view on the next resume. */
    public void stop() {
        if (disposed) return;
        disposed = true;
        movie.stop();
        if (cameraHandler != null) {
            cameraHandler.post(() -> {
                generation++;
                desiredSurfaces = null;
                closeCamera();
                finishCameraIfStopped();
            });
        } else {
            compositor.releaseSurfaces();
            if (stillBitmap != null) { stillBitmap.recycle(); stillBitmap = null; }
        }
    }

    /** Quad is TL, TR, BR, BL in normalized upright camera image coordinates. */
    public void overlay(float[] quad, float photoAspect, float videoAspect,
                        boolean cover, boolean fullscreen) {
        float pa = validAspect(photoAspect) ? photoAspect : 1f;
        float va = validAspect(videoAspect) ? videoAspect : 16f/9f;
        movie.place(quad==null?null:quad.clone(),frameAspect,stillMode,pa,va,cover,fullscreen);
        gl.requestRender();
    }

    private static boolean validAspect(float f) { return Float.isFinite(f) && f > 0.01f; }

    private void surfacesReady(SurfaceBundle b) {
        main.post(() -> {
            if (disposed || !compositor.isCurrent(b)) return;
            uiSurfaces = b;

            if (started && cameraHandler != null) cameraHandler.post(() -> replaceSurfaces(b));
        });
    }

    private void error(String message) {
        main.post(() -> { if (!disposed) listener.onCameraError(message); });
    }

    // Camera ownership stays on cameraHandler, except ImageReader consumption and closing
    // which stay on frameHandler.
    private void replaceSurfaces(SurfaceBundle b) {
        if (disposed || !compositor.isCurrent(b)) return;
        if (desiredSurfaces == b) return;
        generation++;
        desiredSurfaces = b;
        closeCamera();
        maybeOpen();
    }

    @SuppressLint("MissingPermission")
    private void maybeOpen() {
        if (disposed || opening || camera != null || desiredSurfaces == null) return;
        final int gen = generation;
        final SurfaceBundle bundle = desiredSurfaces;
        try {
            CameraManager cm = (CameraManager) host.getSystemService(Context.CAMERA_SERVICE);
            String id = null;
            CameraCharacteristics cc = null;
            for (String candidate : cm.getCameraIdList()) {
                CameraCharacteristics c = cm.getCameraCharacteristics(candidate);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (id == null || (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK)) {
                    id = candidate; cc = c;
                }
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) break;
            }
            if (id == null || cc == null) throw new IllegalStateException("设备没有可用相机");
            StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) throw new IllegalStateException("设备未提供相机配置");
            Size size = chooseSize(map.getOutputSizes(SurfaceTexture.class),
                    map.getOutputSizes(ImageFormat.YUV_420_888));
            if (size == null) throw new IllegalStateException("相机没有兼容的预览与分析尺寸");
            Integer sensor = cc.get(CameraCharacteristics.SENSOR_ORIENTATION);
            Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
            boolean front = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT;
            int degrees = ((sensor == null ? 90 : sensor) + (front ? displayDegrees : -displayDegrees) + 360) % 360;
            int rotation = ((degrees + 45) / 90 * 90) % 360;
            currentRotation = rotation;
            boolean swapped = rotation == 90 || rotation == 270;
            frameAspect = swapped ? (float)size.getHeight()/size.getWidth() : (float)size.getWidth()/size.getHeight();
            bundle.cameraTexture.setDefaultBufferSize(size.getWidth(), size.getHeight());
            gl.requestRender();
            final Size selected = size;
            opening = true;
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice device) {
                    opening = false;
                    if (disposed || gen != generation || !compositor.isCurrent(bundle)) {
                        device.close();
                        if (disposed) finishCameraIfStopped(); else maybeOpen();
                        return;
                    }
                    camera = device;
                    createSession(device, bundle, selected, rotation, gen);
                }
                @Override public void onDisconnected(CameraDevice device) {
                    opening = false;
                    device.close();
                    if (camera == device) { camera = null; closeSessionAndReader(); }
                    if (disposed) finishCameraIfStopped();
                    else if (gen != generation) maybeOpen();
                    else error("相机已断开，请返回后重试");
                }
                @Override public void onError(CameraDevice device, int code) {
                    opening = false;
                    device.close();
                    if (camera == device) { camera = null; closeSessionAndReader(); }
                    if (disposed) finishCameraIfStopped();
                    else if (gen != generation) maybeOpen();
                    else error("相机错误 " + code);
                }
            }, cameraHandler);
        } catch (Exception e) {
            opening = false;
            error("无法打开相机，错误信息 " + e.getMessage());
            if (disposed) finishCameraIfStopped();
        }
    }

    private static Size chooseSize(Size[] preview, Size[] analysis) {
        if (preview == null || analysis == null) return null;
        Size best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (Size p : preview) {
            int w=p.getWidth(), h=p.getHeight();
            if (w < 640 || h < 480 || w > 1920 || h > 1080) continue;
            boolean match = false;
            for (Size a : analysis) if (p.equals(a)) { match = true; break; }
            if (!match) continue;
            double aspect = (double)w/h;
            double aspectCost = Math.min(Math.abs(aspect - 4.0/3.0), Math.abs(aspect - 16.0/9.0) + .14);
            double score = 5 * aspectCost + Math.abs(Math.log((double)w/960.0));
            if (score < bestScore) { bestScore=score; best=p; }
        }
        return best;
    }

    private void createSession(CameraDevice device, SurfaceBundle bundle, Size size, int rotation, int gen) {
        try {
            ImageReader local = ImageReader.newInstance(size.getWidth(), size.getHeight(),
                    ImageFormat.YUV_420_888, 3);
            reader = local;
            local.setOnImageAvailableListener(r -> processFrame(r, rotation), frameHandler);
            CaptureRequest.Builder request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            request.addTarget(bundle.cameraSurface);
            request.addTarget(local.getSurface());
            int[] af = null;
            try {
                CameraManager cm = (CameraManager) host.getSystemService(Context.CAMERA_SERVICE);
                CameraCharacteristics characteristics = cm.getCameraCharacteristics(device.getId());
                af = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
                if (Build.VERSION.SDK_INT >= 31) {
                    int[] modes = characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES);
                    if (modes != null) for (int mode : modes) {
                        if (mode == CaptureRequest.SCALER_ROTATE_AND_CROP_NONE) {
                            request.set(CaptureRequest.SCALER_ROTATE_AND_CROP, mode);
                            break;
                        }
                    }
                }
            } catch (Exception ignored) { }
            if (af != null) for (int mode : af) {
                if (mode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) {
                    request.set(CaptureRequest.CONTROL_AF_MODE, mode);
                    break;
                }
            }
            device.createCaptureSession(Arrays.asList(bundle.cameraSurface, local.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    if (disposed || gen != generation || camera != device) { s.close(); return; }
                    session = s;
                    try { s.setRepeatingRequest(request.build(), null, cameraHandler); }
                    catch (Exception e) { error("无法启动预览，错误信息 " + e.getMessage()); closeCamera(); }
                }
                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    s.close();
                    if (!disposed && gen == generation && camera == device) {
                        error("设备不支持当前预览分辨率");
                        closeCamera();
                    }
                }
            }, cameraHandler);
        } catch (Exception e) {
            error("无法配置相机，错误信息 " + e.getMessage());
            closeCamera();
        }
    }

    private void processFrame(ImageReader source, int rotation) {
        Image image = null;
        Mat raw = null, upright = null, resized = null;
        try {
            if (disposed) return;
            image = source.acquireLatestImage();
            if (image == null) return;
            int width = image.getWidth(), height = image.getHeight();
            Image.Plane y = image.getPlanes()[0];
            ByteBuffer buf = y.getBuffer().duplicate();
            int base = buf.position(), rowStride = y.getRowStride(), pixelStride = y.getPixelStride();
            byte[] pixels = new byte[width * height];
            for (int row=0; row<height; row++) {
                int offset = base + row*rowStride;
                if (pixelStride == 1) {
                    buf.position(offset);
                    buf.get(pixels, row*width, width);
                } else {
                    for (int col=0; col<width; col++) pixels[row*width+col] = buf.get(offset+col*pixelStride);
                }
            }
            image.close(); image = null;
            if (disposed) return;
            raw = new Mat(height, width, org.opencv.core.CvType.CV_8UC1);
            raw.put(0, 0, pixels);
            upright = new Mat();
            if (rotation == 90) Core.rotate(raw, upright, Core.ROTATE_90_CLOCKWISE);
            else if (rotation == 180) Core.rotate(raw, upright, Core.ROTATE_180);
            else if (rotation == 270) Core.rotate(raw, upright, Core.ROTATE_90_COUNTERCLOCKWISE);
            else raw.copyTo(upright);
            int longSide = Math.max(upright.cols(), upright.rows());
            Mat output = upright;
            if (longSide > 900) {
                double scale = 900.0 / longSide;
                resized = new Mat();
                Imgproc.resize(upright, resized, new org.opencv.core.Size(
                        Math.round(upright.cols()*scale), Math.round(upright.rows()*scale)),
                        0, 0, Imgproc.INTER_AREA);
                output = resized;
            }
            if (!disposed) listener.onFrame(output, SystemClock.elapsedRealtime());
        } catch (RuntimeException e) {
            if (!disposed) Log.w(TAG, "Frame processing failed", e);
        } finally {
            if (image != null) image.close();
            if (resized != null) resized.release();
            if (upright != null) upright.release();
            if (raw != null) raw.release();
        }
    }

    private void closeSessionAndReader() {
        if (session != null) { session.close(); session = null; }
        if (reader != null) {
            ImageReader old = reader;
            reader = null;
            old.setOnImageAvailableListener(null, null);
            if (frameHandler != null) frameHandler.post(old::close); else old.close();
        }
    }

    private void closeCamera() {
        closeSessionAndReader();
        if (camera != null) { camera.close(); camera = null; }
    }

    private void finishCameraIfStopped() {
        if (!disposed || opening || cameraFinished) return;
        cameraFinished = true;
        compositor.releaseSurfaces();
        if (frameThread != null) frameThread.quitSafely();
        if (cameraThread != null) cameraThread.quitSafely();
    }

    private static final class SurfaceBundle {
        final SurfaceTexture cameraTexture;
        final Surface cameraSurface;
        final AtomicBoolean cameraPending = new AtomicBoolean();
        boolean hasCamera;
        SurfaceBundle(int cameraTex, GLSurfaceView gl) {
            cameraTexture = new SurfaceTexture(cameraTex);
            cameraSurface = new Surface(cameraTexture);
            cameraTexture.setOnFrameAvailableListener(t -> { cameraPending.set(true); gl.requestRender(); });
        }
        void release() {
            cameraTexture.setOnFrameAvailableListener(null);
            cameraSurface.release();
            cameraTexture.release();
        }
    }

    private final class Compositor implements GLSurfaceView.Renderer {
        private final Object lock = new Object();
        private SurfaceBundle bundle;
        private int program, cameraTex, posLoc, uvLoc, matrixLoc, scaleLoc, modeLoc, samplerLoc;
        private int stillProgram, stillTex, stillPos, stillUv, stillSampler;
        private boolean stillUploaded;
        private int width = 1, height = 1;
        private final float[] cameraMatrix = new float[16];
        private final FloatBuffer positions = buffer(12), texcoords = buffer(8);

        boolean isCurrent(SurfaceBundle b) { synchronized (lock) { return bundle == b; } }
        void releaseSurfaces() {
            synchronized (lock) {
                if (bundle != null) { bundle.release(); bundle = null; }
            }
        }

        @Override public void onSurfaceCreated(GL10 unused, EGLConfig config) {
            synchronized (lock) {
                if (bundle != null) { bundle.release(); bundle = null; }
                if (disposed) return;
                try {
                    program = link(VERTEX, FRAGMENT);
                    posLoc = GLES20.glGetAttribLocation(program, "aPosition");
                    uvLoc = GLES20.glGetAttribLocation(program, "aUv");
                    matrixLoc = GLES20.glGetUniformLocation(program, "uMatrix");
                    scaleLoc = GLES20.glGetUniformLocation(program, "uScale");
                    modeLoc = GLES20.glGetUniformLocation(program, "uVideo");
                    samplerLoc = GLES20.glGetUniformLocation(program, "uTexture");
                    int[] textures = new int[2];
                    GLES20.glGenTextures(1, textures, 0);
                    cameraTex = textures[0];
                    setupTexture(cameraTex);
                    stillProgram = link(VERTEX, FRAGMENT_2D);
                    stillPos = GLES20.glGetAttribLocation(stillProgram, "aPosition");
                    stillUv = GLES20.glGetAttribLocation(stillProgram, "aUv");
                    stillSampler = GLES20.glGetUniformLocation(stillProgram, "uTexture");
                    GLES20.glGenTextures(1, textures, 0);
                    stillTex = textures[0];
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, stillTex);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
                    stillUploaded = false;
                    bundle = new SurfaceBundle(cameraTex, gl);
                    surfacesReady(bundle);
                } catch (RuntimeException e) {
                    error("视频渲染初始化失败，错误信息 " + e.getMessage());
                }
            }
        }

        @Override public void onSurfaceChanged(GL10 unused, int w, int h) {
            width = Math.max(1,w); height = Math.max(1,h);
            GLES20.glViewport(0, 0, width, height);
        }

        @Override public void onDrawFrame(GL10 unused) {
            synchronized (lock) {
                GLES20.glClearColor(0,0,0,1);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                if (bundle == null || disposed) return;
                try {
                    if (bundle.cameraPending.getAndSet(false)) {
                        bundle.cameraTexture.updateTexImage();
                        bundle.cameraTexture.getTransformMatrix(cameraMatrix);
                        bundle.hasCamera = true;
                    }
                } catch (RuntimeException e) { Log.w(TAG, "Texture update failed", e); }

                float viewAspect = (float)width/height;
                GLES20.glUseProgram(program);
                if (stillMode) {
                    if (!stillUploaded && stillBitmap != null) {
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, stillTex);
                        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, stillBitmap, 0);
                        stillUploaded = true;
                    }
                    if (stillUploaded) drawStill(ArMath.centerFit(frameAspect, viewAspect));
                } else if (bundle.hasCamera) {
                    float[] crop = ArMath.centerCrop(frameAspect, viewAspect);
                    float[] uv = new float[8];
                    float[] xs = {0,1,0,1}, ys = {0,0,1,1};
                    for (int i=0;i<4;i++) {
                        float x=(xs[i]-.5f)/crop[0]+.5f, y=(ys[i]-.5f)/crop[1]+.5f;
                        float[] s = ArMath.toSensor(x, y, currentRotation);
                        uv[2*i]=s[0]; uv[2*i+1]=1f-s[1];
                    }
                    draw(new float[] {-1,1,1, 1,1,1, -1,-1,1, 1,-1,1},
                            uv, cameraTex, cameraMatrix, 0, new float[] {1,1});
                }
            }
        }

        private void drawStill(float[] scale) {
            float x=scale[0], y=scale[1];
            float[] pos={-x,y,1, x,y,1, -x,-y,1, x,-y,1};
            positions.clear(); positions.put(pos); positions.position(0);
            texcoords.clear(); texcoords.put(UNIT_UV); texcoords.position(0);
            GLES20.glUseProgram(stillProgram);
            GLES20.glEnableVertexAttribArray(stillPos);
            GLES20.glEnableVertexAttribArray(stillUv);
            GLES20.glVertexAttribPointer(stillPos, 3, GLES20.GL_FLOAT, false, 0, positions);
            GLES20.glVertexAttribPointer(stillUv, 2, GLES20.GL_FLOAT, false, 0, texcoords);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, stillTex);
            GLES20.glUniform1i(stillSampler, 0);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(stillPos);
            GLES20.glDisableVertexAttribArray(stillUv);
            GLES20.glUseProgram(program);
        }

        private void draw(float[] pos, float[] uv, int texture, float[] matrix, int mode, float[] scale) {
            positions.clear(); positions.put(pos); positions.position(0);
            texcoords.clear(); texcoords.put(uv); texcoords.position(0);
            GLES20.glEnableVertexAttribArray(posLoc);
            GLES20.glEnableVertexAttribArray(uvLoc);
            GLES20.glVertexAttribPointer(posLoc, 3, GLES20.GL_FLOAT, false, 0, positions);
            GLES20.glVertexAttribPointer(uvLoc, 2, GLES20.GL_FLOAT, false, 0, texcoords);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture);
            GLES20.glUniform1i(samplerLoc, 0);
            GLES20.glUniform1i(modeLoc, mode);
            GLES20.glUniform2f(scaleLoc, scale[0], scale[1]);
            GLES20.glUniformMatrix4fv(matrixLoc, 1, false, matrix, 0);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(posLoc);
            GLES20.glDisableVertexAttribArray(uvLoc);
        }
    }

    private volatile int currentRotation;
    private static final float[] UNIT_UV = {0,0, 1,0, 0,1, 1,1};
    private static FloatBuffer buffer(int count) {
        return ByteBuffer.allocateDirect(count*4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    }
    private static void setupTexture(int id) {
        int target=GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
        GLES20.glBindTexture(target, id);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }
    private static int shader(int type, String source) {
        int id=GLES20.glCreateShader(type);
        GLES20.glShaderSource(id, source); GLES20.glCompileShader(id);
        int[] status = new int[1];
        GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, status, 0);
        if (status[0] == 0) {
            String log=GLES20.glGetShaderInfoLog(id);
            GLES20.glDeleteShader(id);
            throw new IllegalStateException(log);
        }
        return id;
    }
    private static int link(String vertex, String fragment) {
        int v=shader(GLES20.GL_VERTEX_SHADER, vertex), f=shader(GLES20.GL_FRAGMENT_SHADER, fragment);
        int p=GLES20.glCreateProgram();
        GLES20.glAttachShader(p,v); GLES20.glAttachShader(p,f); GLES20.glLinkProgram(p);
        int[] status=new int[1]; GLES20.glGetProgramiv(p,GLES20.GL_LINK_STATUS,status,0);
        GLES20.glDeleteShader(v); GLES20.glDeleteShader(f);
        if (status[0] == 0) {
            String log=GLES20.glGetProgramInfoLog(p); GLES20.glDeleteProgram(p);
            throw new IllegalStateException(log);
        }
        return p;
    }

    private static final String VERTEX =
            "attribute vec3 aPosition; attribute vec2 aUv; varying mediump vec2 vUv;" +
            "void main(){ gl_Position=vec4(aPosition.xy,0.0,aPosition.z); vUv=aUv; }";
    private static final String FRAGMENT =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float; uniform samplerExternalOES uTexture;" +
            "uniform mat4 uMatrix; uniform vec2 uScale; uniform int uVideo; varying mediump vec2 vUv;" +
            "void main(){ vec2 uv=vUv;" +
            "if(uVideo==1){ uv=(uv-vec2(0.5))*uScale+vec2(0.5);" +
            "if(uv.x<0.0||uv.x>1.0||uv.y<0.0||uv.y>1.0){gl_FragColor=vec4(0.,0.,0.,1.);return;}" +
            "uv.y=1.0-uv.y; }" +
            "vec2 st=(uMatrix*vec4(uv,0.0,1.0)).xy; gl_FragColor=texture2D(uTexture,st); }";
    private static final String FRAGMENT_2D =
            "precision mediump float; uniform sampler2D uTexture; varying mediump vec2 vUv;" +
            "void main(){ gl_FragColor=texture2D(uTexture,vUv); }";
}
