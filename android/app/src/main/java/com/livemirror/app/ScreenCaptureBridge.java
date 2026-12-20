package com.livemirror.app;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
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
    private String hubBase = "http://127.0.0.1:18083";

    public ScreenCaptureBridge(Activity activity, WebView webView) {
        this.activity = activity;
        this.webView = webView;
        this.mpm = (MediaProjectionManager) activity.getSystemService(Activity.MEDIA_PROJECTION_SERVICE);
        ScreenCaptureService.sWebView = webView;
        ScreenCaptureService.postStatus("Bridge init");
    }

    @JavascriptInterface
    public void logStatus(String msg) {
        ScreenCaptureService.postStatus("JS: " + msg);
    }

    @JavascriptInterface
    public void startHttp(final String hub) {
        if (hub != null && hub.length() > 0) this.hubBase = hub;
        activity.runOnUiThread(new Runnable() {
            public void run() {
                if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    activity.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2002);
                } else if (mpm != null) {
                    activity.startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
                }
            }
        });
    }

    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        if (req == 2002 && mpm != null) {
            activity.startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
        }
    }

    @JavascriptInterface
    public void start(final int w, final int h, final int f) {
        startHttp("http://127.0.0.1:18083");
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
        ScreenCaptureService.postStatus("onActivityResult rc=" + requestCode + " res=" + resultCode + " data=" + (data != null));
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
