package com.livemirror.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;
import android.webkit.*;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

public class MainActivity extends Activity {
    private WebView webView;
    private PermissionRequest pendingPerm;
    private static final int REQ_MEDIA_PROJ = 1001;
    private static final int REQ_AUDIO = 1002;
    private ServerSocket serverSocket;
    private volatile boolean serverRunning = false;
    private final Map<String, CompletableFuture<String>> answerMap = new ConcurrentHashMap<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        webView = new WebView(this);
        setContentView(webView);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        if (Build.VERSION.SDK_INT >= 21) s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (request.getUrl().toString().startsWith("https://appassets.androidplatform.net/")) {
                    try {
                        InputStream is = getAssets().open("index.html");
                        return new WebResourceResponse("text/html", "UTF-8", is);
                    } catch (IOException e) { e.printStackTrace(); }
                }
                return null;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> {
                    for (String res : request.getResources()) {
                        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res)) {
                            pendingPerm = request;
                            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJ);
                            return;
                        }
                    }
                    request.grant(request.getResources());
                });
            }
        });

        if (Build.VERSION.SDK_INT >= 23) {
            if (checkSelfPermission("android.permission.RECORD_AUDIO") != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{"android.permission.RECORD_AUDIO"}, REQ_AUDIO);
            }
        }
        webView.addJavascriptInterface(new Bridge(), "AndroidBridge");
        webView.loadUrl("https://appassets.androidplatform.net/index.html");
    }

    class Bridge {
        @JavascriptInterface
        public String isTv() {
            return getPackageManager().hasSystemFeature(PackageManager.FEATURE_LEANBACK) ? "true" : "false";
        }
        @JavascriptInterface
        public String getLocalIp() {
            try {
                Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
                while (nis.hasMoreElements()) {
                    NetworkInterface ni = nis.nextElement();
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    Enumeration<InetAddress> addrs = ni.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        InetAddress a = addrs.nextElement();
                        if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
                    }
                }
            } catch (Exception e) { e.printStackTrace(); }
            return "127.0.0.1";
        }
        @JavascriptInterface
        public void startServer(int port) {
            if (serverRunning) return;
            serverRunning = true;
            new Thread(() -> {
                try {
                    serverSocket = new ServerSocket(port);
                    while (serverRunning) {
                        Socket client = serverSocket.accept();
                        handleClient(client);
                    }
                } catch (Exception e) { e.printStackTrace(); }
            }).start();
        }
        @JavascriptInterface
        public void submitAnswer(String reqId, String json) {
            CompletableFuture<String> f = answerMap.remove(reqId);
            if (f != null) f.complete(json);
        }
        @JavascriptInterface
        public void keepScreenOn(boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }
    }

    private void handleClient(Socket sock) {
        new Thread(() -> {
            try (Socket s = sock) {
                s.setSoTimeout(8000);
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                String line; int contentLength = 0; String method = "", path = "";
                if ((line = in.readLine()) != null) {
                    String[] parts = line.split(" ");
                    if (parts.length >= 2) { method = parts[0]; path = parts[1]; }
                }
                while ((line = in.readLine()) != null && !line.isEmpty()) {
                    if (line.toLowerCase().startsWith("content-length:")) contentLength = Integer.parseInt(line.substring(15).trim());
                }
                String body = "";
                if (contentLength > 0) {
                    char[] buf = new char[contentLength];
                    int read = 0;
                    while (read < contentLength) {
                        int r = in.read(buf, read, contentLength - read);
                        if (r < 0) break;
                        read += r;
                    }
                    body = new String(buf, 0, read);
                }
                OutputStream out = s.getOutputStream();
                String respBody;
                if ("OPTIONS".equals(method)) { sendResp(out, 204, ""); return; }
                else if ("GET".equals(method) && "/ping".equals(path)) respBody = "{\"app\":\"LiveMirror\",\"status\":\"ok\"}";
                else if ("POST".equals(method) && "/offer".equals(path)) respBody = handleOffer(body);
                else respBody = "{\"error\":\"not found\"}";
                sendResp(out, 200, respBody);
            } catch (Exception e) { e.printStackTrace(); }
        }).start();
    }

    private String handleOffer(String body) {
        try {
            String pin = extractJsonString(body, "pin");
            String sdp = extractJsonString(body, "sdp");
            String reqId = UUID.randomUUID().toString();
            CompletableFuture<String> fut = new CompletableFuture<>();
            answerMap.put(reqId, fut);
            String js = "window.__onOffer && window.__onOffer(" + jsStr(pin) + "," + jsStr(sdp) + "," + jsStr(reqId) + ")";
            runOnUiThread(() -> webView.evaluateJavascript(js, null));
            return fut.get(6, TimeUnit.SECONDS);
        } catch (Exception e) {
            return "{\"error\":" + jsStr(String.valueOf(e.getMessage())) + "}";
        }
    }

    private static String extractJsonString(String json, String key) {
        String pat = "\"" + key + "\"";
        int i = json.indexOf(pat);
        if (i < 0) return "";
        int colon = json.indexOf(':', i + pat.length());
        if (colon < 0) return "";
        int q1 = json.indexOf('"', colon + 1);
        if (q1 < 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int j = q1 + 1; j < json.length(); j++) {
            char c = json.charAt(j);
            if (c == '\\' && j + 1 < json.length()) {
                char n = json.charAt(++j);
                if (n == 'n') sb.append('\n');
                else if (n == 'r') sb.append('\r');
                else if (n == 't') sb.append('\t');
                else sb.append(n);
            } else if (c == '"') break;
            else sb.append(c);
        }
        return sb.toString();
    }

    private static String jsStr(String s) {
        if (s == null) return "\"\"";
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\"";
    }

    private void sendResp(OutputStream out, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + (code == 204 ? " No Content" : " OK") + "\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: Content-Type\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: " + b.length + "\r\n" +
                "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        if (b.length > 0) out.write(b);
        out.flush();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_MEDIA_PROJ && pendingPerm != null) {
            if (resultCode == RESULT_OK) pendingPerm.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE, PermissionRequest.RESOURCE_AUDIO_CAPTURE});
            else pendingPerm.deny();
            pendingPerm = null;
        }
    }

    @Override
    public void onBackPressed() {
        webView.evaluateJavascript("window.goHome && window.goHome()", null);
    }
}

    private void handleClient(Socket sock) {
        new Thread(() -> {
            try (Socket s = sock) {
                s.setSoTimeout(8000);
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                String line; int contentLength = 0; String method = "", path = "";
                if ((line = in.readLine()) != null) {
                    String[] parts = line.split(" ");
                    if (parts.length >= 2) { method = parts[0]; path = parts[1]; }
                }
                while ((line = in.readLine()) != null && !line.isEmpty()) {
                    if (line.toLowerCase().startsWith("content-length:")) contentLength = Integer.parseInt(line.substring(15).trim());
                }
                String body = "";
                if (contentLength > 0) {
                    char[] buf = new char[contentLength];
                    int read = 0;
                    while (read < contentLength) {
                        int r = in.read(buf, read, contentLength - read);
                        if (r < 0) break;
                        read += r;
                    }
                    body = new String(buf, 0, read);
                }
                OutputStream out = s.getOutputStream();
                String respBody;
                if ("OPTIONS".equals(method)) { sendResp(out, 204, ""); return; }
                else if ("GET".equals(method) && "/ping".equals(path)) respBody = "{\"app\":\"LiveMirror\",\"status\":\"ok\"}";
                else if ("POST".equals(method) && "/offer".equals(path)) respBody = handleOffer(body);
                else respBody = "{\"error\":\"not found\"}";
                sendResp(out, 200, respBody);
            } catch (Exception e) { e.printStackTrace(); }
        }).start();
    }

    private String handleOffer(String body) {
        try {
            String pin = extractJsonString(body, "pin");
            String sdp = extractJsonString(body, "sdp");
            String reqId = UUID.randomUUID().toString();
            CompletableFuture<String> fut = new CompletableFuture<>();
            answerMap.put(reqId, fut);
            String js = "window.__onOffer && window.__onOffer(" + jsStr(pin) + "," + jsStr(sdp) + "," + jsStr(reqId) + ")";
            runOnUiThread(() -> webView.evaluateJavascript(js, null));
            return fut.get(6, TimeUnit.SECONDS);
        } catch (Exception e) {
            return "{\"error\":" + jsStr(String.valueOf(e.getMessage())) + "}";
        }
    }

    private static String extractJsonString(String json, String key) {
        String pat = "\"" + key + "\"";
        int i = json.indexOf(pat);
        if (i < 0) return "";
        int colon = json.indexOf(':', i + pat.length());
        if (colon < 0) return "";
        int q1 = json.indexOf('"', colon + 1);
        if (q1 < 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int j = q1 + 1; j < json.length(); j++) {
            char c = json.charAt(j);
            if (c == '\\' && j + 1 < json.length()) {
                char n = json.charAt(++j);
                if (n == 'n') sb.append('\n');
                else if (n == 'r') sb.append('\r');
                else if (n == 't') sb.append('\t');
                else sb.append(n);
            } else if (c == '"') break;
            else sb.append(c);
        }
        return sb.toString();
    }

    private static String jsStr(String s) {
        if (s == null) return "\"\"";
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\"";
    }

    private void sendResp(OutputStream out, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + (code == 204 ? " No Content" : " OK") + "\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: Content-Type\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: " + b.length + "\r\n" +
                "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        if (b.length > 0) out.write(b);
        out.flush();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_MEDIA_PROJ && pendingPerm != null) {
            if (resultCode == RESULT_OK) pendingPerm.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE, PermissionRequest.RESOURCE_AUDIO_CAPTURE});
            else pendingPerm.deny();
            pendingPerm = null;
        }
    }

    @Override
    public void onBackPressed() {
        webView.evaluateJavascript("window.goHome && window.goHome()", null);
    }
}
