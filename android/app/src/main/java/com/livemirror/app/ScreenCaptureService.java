package com.livemirror.app;

import android.app.Notification;
import android.media.AudioRecord;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioFormat;
import android.media.AudioAttributes;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.webkit.WebView;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicReference;

public class ScreenCaptureService extends Service {
    public static WebView sWebView;
    private static final String CHANNEL_ID = "screen_capture";
    private MediaProjection projection;
    private VirtualDisplay vd;
    private ImageReader reader;
    private HandlerThread thread;
    private Handler handler;
    private int w = 1280, h = 720, fps = 20;
    private long lastSent = 0;
    private int frameCount = 0;
    private volatile boolean running = true;
    private AudioRecord audioRecord;
    private Thread audioThread;
    private String hubBase = "http://127.0.0.1:18083";
    private final AtomicReference<byte[]> pending = new AtomicReference<>();
    private final ByteArrayOutputStream baos = new ByteArrayOutputStream();

    public static void postStatus(final String msg) {
        new Thread(new Runnable() {
            public void run() {
                HttpURLConnection c = null;
                try {
                    URL u = new URL("http://127.0.0.1:18083/status");
                    c = (HttpURLConnection) u.openConnection();
                    c.setConnectTimeout(1000);
                    c.setReadTimeout(1000);
                    c.setRequestMethod("POST");
                    c.setDoOutput(true);
                    byte[] b = msg.getBytes("UTF-8");
                    c.setFixedLengthStreamingMode(b.length);
                    OutputStream os = c.getOutputStream();
                    os.write(b);
                    os.close();
                    c.getResponseCode();
                } catch (Exception e) {
                } finally {
                    if (c != null) c.disconnect();
                }
            }
        }).start();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Трансляция экрана", NotificationManager.IMPORTANCE_LOW);
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(ch);
        }
        postStatus("Service onCreate");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        postStatus("Service onStartCommand hasData=" + (intent != null && intent.hasExtra("data")));
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setContentTitle("HTTP-трансляция экрана")
         .setContentText("Отправка кадров на " + hubBase)
         .setSmallIcon(android.R.drawable.ic_menu_camera)
         .setOngoing(true);
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1001, b.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1001, b.build());
        }
        postStatus("startForeground OK");

        if (intent == null || !intent.hasExtra("data")) return START_NOT_STICKY;

        try {
            if (intent.hasExtra("hub")) hubBase = intent.getStringExtra("hub");
            w = intent.getIntExtra("w", 1280);
            h = intent.getIntExtra("h", 720);
            fps = intent.getIntExtra("fps", 20);
            int code = intent.getIntExtra("code", 0);
            Intent data = intent.getParcelableExtra("data");

            startSender();

            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            projection = mpm.getMediaProjection(code, data);
            if (projection == null) {
                postStatus("ERROR projection is null");
                stopSelf();
                return START_NOT_STICKY;
            }

            thread = new HandlerThread("Cap");
            thread.start();
            handler = new Handler(thread.getLooper());

            projection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    postStatus("MediaProjection onStop");
                    stopSelf();
                }
            }, handler);
            postStatus("registerCallback OK");
            startAudioCapture(projection);

            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
            vd = projection.createVirtualDisplay(
                    "HttpCast", w, h,
                    getResources().getDisplayMetrics().densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.getSurface(), null, handler);
            postStatus("createVirtualDisplay OK");

            reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                public void onImageAvailable(ImageReader r) {
                    long now = System.currentTimeMillis();
                    long min = 1000L / Math.max(1, fps);
                    if (now - lastSent < min) {
                        Image tmp = r.acquireLatestImage();
                        if (tmp != null) tmp.close();
                        return;
                    }
                    lastSent = now;
                    Image img = r.acquireLatestImage();
                    if (img == null) return;
                    try {
                        Image.Plane p0 = img.getPlanes()[0];
                        ByteBuffer buf = p0.getBuffer();
                        buf.rewind();
                        int ps = p0.getPixelStride();
                        int rs = p0.getRowStride();
                        int paddedWidth = rs / ps;
                        Bitmap bmp = Bitmap.createBitmap(paddedWidth, h, Bitmap.Config.ARGB_8888);
                        bmp.copyPixelsFromBuffer(buf);
                        Bitmap crop = Bitmap.createBitmap(bmp, 0, 0, w, h);
                        baos.reset();
                        crop.compress(Bitmap.CompressFormat.JPEG, 50, baos);
                        pending.set(baos.toByteArray());
                        frameCount++;
                        if (frameCount == 1) postStatus("First image encoded size=" + baos.size());
                        crop.recycle();
                        if (crop != bmp) bmp.recycle();
                    } catch (Exception e) {
                        postStatus("Image err: " + e);
                    } finally {
                        img.close();
                    }
                }
            }, handler);
        } catch (Exception e) {
            postStatus("Service ERROR: " + e);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    
    private void startAudioCapture(MediaProjection proj) {
        if (android.os.Build.VERSION.SDK_INT < 29) { postStatus("Audio: API<29"); return; }
        try {
            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(proj)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build();
            AudioFormat fmt = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(44100).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build();
            int minBuf = AudioRecord.getMinBufferSize(44100, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf < 8192) minBuf = 8192;
            audioRecord = new AudioRecord.Builder().setAudioPlaybackCaptureConfig(cfg)
                    .setAudioFormat(fmt).setBufferSizeInBytes(minBuf * 2).build();
            audioRecord.startRecording();
            postStatus("Audio record started");
            audioThread = new Thread(new Runnable() {
                public void run() {
                    byte[] buf = new byte[4096];
                    while (running && audioRecord != null) {
                        int n = audioRecord.read(buf, 0, buf.length);
                        if (n > 0) sendAudio(buf, n);
                    }
                }
            });
            audioThread.start();
        } catch (Exception e) { postStatus("Audio ERROR: " + e); }
    }

    private void sendAudio(byte[] buf, int len) {
        HttpURLConnection conn = null;
        try {
            URL u = new URL(hubBase + "/audio");
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(1200); conn.setReadTimeout(1200);
            conn.setRequestMethod("POST"); conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(len);
            OutputStream os = conn.getOutputStream();
            os.write(buf, 0, len); os.flush(); os.close();
            conn.getResponseCode();
        } catch (Exception e) {} finally { if (conn != null) conn.disconnect(); }
    }

    private void startSender() {
        new Thread(new Runnable() {
            public void run() {
                while (running) {
                    byte[] data = pending.getAndSet(null);
                    if (data != null) sendFrame(data);
                    else try { Thread.sleep(15); } catch (Exception e) {}
                }
            }
        }).start();
    }

    private void sendFrame(byte[] data) {
        if (hubBase == null || data == null) return;
        HttpURLConnection conn = null;
        try {
            URL u = new URL(hubBase + "/frame");
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(1200);
            conn.setReadTimeout(1200);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "image/jpeg");
            conn.setFixedLengthStreamingMode(data.length);
            OutputStream os = conn.getOutputStream();
            os.write(data);
            os.flush();
            os.close();
            int code = conn.getResponseCode();
            if (frameCount == 1 && code == 200) postStatus("Hub accepted first frame");
        } catch (Exception e) {
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        try { if (audioRecord != null) { audioRecord.stop(); audioRecord.release(); audioRecord = null; } } catch (Exception e) {}
        if (vd != null) { vd.release(); vd = null; }
        if (projection != null) { projection.stop(); projection = null; }
        if (reader != null) { reader.close(); reader = null; }
        if (thread != null) { thread.quitSafely(); thread = null; }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
