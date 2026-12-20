import os, re, shutil

ROOT = '/storage/emulated/0/Live/android'
HTML = os.path.join(ROOT, 'app/src/main/assets/index.html')
JAVA_DIR = os.path.join(ROOT, 'app/src/main/java/com/livemirror/app')
MAIN = os.path.join(JAVA_DIR, 'MainActivity.java')
MANIFEST = os.path.join(ROOT, 'app/src/main/AndroidManifest.xml')

# 1. index.html: убираем disabled и вешаем кнопку на AndroidCapture.startHttp
s = open(HTML, encoding='utf-8').read()
shutil.copy(HTML, HTML + '.http.bak')
s = re.sub(r'(<button[^>]*id="btnStartCapture"[^>]*?)\s+disabled', r'\1', s)
new_click = r"""$('btnStartCapture').onclick = async () => {
  try {
    toast('Запуск HTTP-трансляции...');
    if (window.AndroidCapture && window.AndroidCapture.startHttp) {
      window.AndroidCapture.startHttp('http://127.0.0.1:18082');
    } else {
      toast('AndroidCapture.startHttp не зарегистрирован');
    }
  } catch (e) {
    toast('Ошибка: ' + (e && e.message ? e.message : e));
  }
};"""
pat = re.compile(r"\$\('btnStartCapture'\)\.onclick\s*=\s*async\s*\(\)\s*=>\s*\{.*?\n\};", re.S)
s = pat.sub(new_click, s, count=1) if pat.search(s) else s + "\n" + new_click
open(HTML, 'w', encoding='utf-8').write(s)
print('OK: index.html обновлён под 18082')

# 2. ScreenCaptureBridge.java
bridge = r'''package com.livemirror.app;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

public class ScreenCaptureBridge {
    private static final int REQ_CAPTURE = 1001;
    private final Activity activity;
    private final WebView webView;
    private final MediaProjectionManager mpm;
    private String hubBase = "http://127.0.0.1:18082";

    public ScreenCaptureBridge(Activity activity, WebView webView) {
        this.activity = activity;
        this.webView = webView;
        this.mpm = (MediaProjectionManager) activity.getSystemService(Activity.MEDIA_PROJECTION_SERVICE);
        ScreenCaptureService.sWebView = webView;
    }

    @JavascriptInterface
    public void startHttp(final String hub) {
        if (hub != null && hub.length() > 0) this.hubBase = hub;
        activity.runOnUiThread(new Runnable() {
            public void run() {
                if (mpm != null) {
                    activity.startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
                }
            }
        });
    }

    @JavascriptInterface
    public void start(final int w, final int h, final int f) {
        startHttp("http://127.0.0.1:18082");
    }

    @JavascriptInterface
    public void stop() {
        activity.runOnUiThread(new Runnable() {
            public void run() {
                activity.stopService(new Intent(activity, ScreenCaptureService.class));
            }
        });
    }

    public void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_CAPTURE || resultCode != Activity.RESULT_OK || data == null) return;
        Intent svc = new Intent(activity, ScreenCaptureService.class);
        svc.putExtra("code", resultCode);
        svc.putExtra("data", data);
        svc.putExtra("w", 1280);
        svc.putExtra("h", 720);
        svc.putExtra("fps", 20);
        svc.putExtra("hub", hubBase);
        if (Build.VERSION.SDK_INT >= 26) activity.startForegroundService(svc);
        else activity.startService(svc);
    }
}
'''
open(os.path.join(JAVA_DIR, 'ScreenCaptureBridge.java'), 'w', encoding='utf-8').write(bridge)

# 3. ScreenCaptureService.java (MediaProjection -> JPEG POST /frame)
service = r'''package com.livemirror.app;

import android.app.Notification;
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
    private volatile boolean running = true;
    private String hubBase = "http://127.0.0.1:18082";
    private final AtomicReference<byte[]> pending = new AtomicReference<>();
    private final ByteArrayOutputStream baos = new ByteArrayOutputStream();

    @Override
    public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Трансляция экрана", NotificationManager.IMPORTANCE_LOW);
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setContentTitle("HTTP-трансляция экрана")
         .setContentText("Кадры отправляются на " + hubBase)
         .setSmallIcon(android.R.drawable.ic_menu_camera)
         .setOngoing(true);
        if (Build.VERSION.SDK_INT >= 29) startForeground(1001, b.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        else startForeground(1001, b.build());

        if (intent != null && intent.hasExtra("data")) {
            if (intent.hasExtra("hub")) hubBase = intent.getStringExtra("hub");
            w = intent.getIntExtra("w", 1280);
            h = intent.getIntExtra("h", 720);
            fps = intent.getIntExtra("fps", 20);
            int code = intent.getIntExtra("code", 0);
            Intent data = intent.getParcelableExtra("data");

            startSender();

            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            projection = mpm.getMediaProjection(code, data);
            if (projection != null) {
                thread = new HandlerThread("Cap");
                thread.start();
                handler = new Handler(thread.getLooper());

                reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
                vd = projection.createVirtualDisplay(
                        "HttpCast", w, h,
                        getResources().getDisplayMetrics().densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        reader.getSurface(), null, handler);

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
                            int ps = p0.getPixelStride();
                            int rs = p0.getRowStride();
                            int paddedWidth = rs / ps;
                            Bitmap bmp = Bitmap.createBitmap(paddedWidth, h, Bitmap.Config.ARGB_8888);
                            bmp.copyPixelsFromBuffer(buf);
                            Bitmap crop = Bitmap.createBitmap(bmp, 0, 0, w, h);
                            baos.reset();
                            crop.compress(Bitmap.CompressFormat.JPEG, 45, baos);
                            pending.set(baos.toByteArray());
                            crop.recycle();
                            if (crop != bmp) bmp.recycle();
                        } catch (Exception e) {
                            e.printStackTrace();
                        } finally {
                            img.close();
                        }
                    }
                }, handler);
            }
        }
        return START_NOT_STICKY;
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
            conn.getResponseCode();
        } catch (Exception e) {
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        if (vd != null) { vd.release(); vd = null; }
        if (projection != null) { projection.stop(); projection = null; }
        if (reader != null) { reader.close(); reader = null; }
        if (thread != null) { thread.quitSafely(); thread = null; }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
'''
open(os.path.join(JAVA_DIR, 'ScreenCaptureService.java'), 'w', encoding='utf-8').write(service)

# 4. MainActivity + Manifest
m = open(MAIN, encoding='utf-8').read()
if 'screenBridge' not in m:
    m = re.sub(r'(class\s+MainActivity\s+extends\s+[^\{]+\{)', r'\1\n    private ScreenCaptureBridge screenBridge;', m, count=1)
    m = re.sub(r'(\b\w*[Ww]eb[Vv]iew\w*)\s*\.loadUrl\(', r'screenBridge = new ScreenCaptureBridge(this, \1);\n        \1.addJavascriptInterface(screenBridge, "AndroidCapture");\n        \1.loadUrl(', m, count=1)
    if 'import android.content.Intent;' not in m:
        m = re.sub(r'(package\s+[\w\.]+;)', r'\1\nimport android.content.Intent;', m, count=1)
    if 'screenBridge.onActivityResult' not in m:
        if 'onActivityResult' in m:
            m = m.replace('super.onActivityResult(requestCode, resultCode, data);',
                          'super.onActivityResult(requestCode, resultCode, data);\n        if (screenBridge != null) screenBridge.onActivityResult(requestCode, resultCode, data);', 1)
        else:
            pos = m.rfind('}')
            m = m[:pos] + '\n    @Override protected void onActivityResult(int rc, int res, Intent d) {\n        super.onActivityResult(rc, res, d);\n        if (screenBridge != null) screenBridge.onActivityResult(rc, res, d);\n    }\n' + m[pos:]
    open(MAIN, 'w', encoding='utf-8').write(m)
    print('OK: MainActivity пропатчен')

man = open(MANIFEST, encoding='utf-8').read()
for perm in ['android.permission.RECORD_AUDIO','android.permission.POST_NOTIFICATIONS','android.permission.FOREGROUND_SERVICE','android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION']:
    if perm not in man:
        man = man.replace('<application', f'    <uses-permission android:name="{perm}" />\n    <application', 1)
if 'usesCleartextTraffic' not in man:
    man = man.replace('<application', '<application android:usesCleartextTraffic="true"', 1)
if 'ScreenCaptureService' not in man:
    man = man.replace('</application>', '    <service android:name=".ScreenCaptureService" android:foregroundServiceType="mediaProjection" android:exported="false" />\n</application>', 1)
open(MANIFEST, 'w', encoding='utf-8').write(man)
print('OK: Manifest пропатчен')
