package com.docusnap.app;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.res.AssetManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {
    private static final int FILE_CHOOSER_REQ = 1001;

    private WebView webView;
    private ValueCallback<Uri[]> fileCallback;
    private LocalAssetServer assetServer;
    private int serverPort = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Start in-process HTTP server for assets so WebAssembly, Web Workers, and fetch() work natively offline
        assetServer = new LocalAssetServer(getAssets());
        try {
            serverPort = assetServer.start();
        } catch (IOException e) {
            Toast.makeText(this, "Asset server error: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }

        webView = new WebView(this);
        setContentView(webView);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setMediaPlaybackRequiresUserGesture(false);

        webView.addJavascriptInterface(new DownloadBridge(), "DocuSnapAndroid");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String scheme = uri.getScheme();
                if ("http".equals(scheme) || "https".equals(scheme)) {
                    String host = uri.getHost();
                    if ("127.0.0.1".equals(host) || "localhost".equals(host)) {
                        return false;
                    }
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    return true;
                }
                return false;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage msg) {
                return true;
            }

            @Override
            public boolean onShowFileChooser(WebView view,
                                             ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (fileCallback != null) {
                    fileCallback.onReceiveValue(null);
                }
                fileCallback = callback;

                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("image/*");
                if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                }
                Intent chooser = Intent.createChooser(intent, "Select document image");
                try {
                    startActivityForResult(chooser, FILE_CHOOSER_REQ);
                } catch (Exception e) {
                    fileCallback = null;
                    Toast.makeText(MainActivity.this, "Cannot open file picker", Toast.LENGTH_SHORT).show();
                    return false;
                }
                return true;
            }
        });

        String startUrl = serverPort > 0
                ? "http://127.0.0.1:" + serverPort + "/index.html"
                : "file:///android_asset/index.html";
        webView.loadUrl(startUrl);
    }

    @Override
    protected void onDestroy() {
        if (assetServer != null) {
            assetServer.stop();
        }
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == FILE_CHOOSER_REQ && fileCallback != null) {
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];
                    for (int i = 0; i < count; i++) {
                        results[i] = data.getClipData().getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    results = new Uri[]{ data.getData() };
                }
            }
            fileCallback.onReceiveValue(results);
            fileCallback = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    public class DownloadBridge {
        private Uri lastSavedUri = null;
        private String lastSavedMime = null;

        @JavascriptInterface
        public boolean saveBase64(String filename, String mimeType, String base64Data) {
            try {
                final String safeName = (filename == null || filename.trim().isEmpty())
                        ? "DocuSnap_Export"
                        : filename.replaceAll("[^a-zA-Z0-9._-]", "_");
                final String safeMime = (mimeType == null || mimeType.trim().isEmpty())
                        ? "application/octet-stream"
                        : mimeType;
                byte[] bytes = Base64.decode(base64Data, Base64.DEFAULT);

                if (Build.VERSION.SDK_INT >= 29) {
                    ContentResolver resolver = getContentResolver();
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Downloads.DISPLAY_NAME, safeName);
                    values.put(MediaStore.Downloads.MIME_TYPE, safeMime);
                    values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                    values.put(MediaStore.Downloads.IS_PENDING, 1);

                    Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (uri == null) return false;
                    try (OutputStream out = resolver.openOutputStream(uri)) {
                        if (out == null) return false;
                        out.write(bytes);
                        out.flush();
                    }
                    ContentValues done = new ContentValues();
                    done.put(MediaStore.Downloads.IS_PENDING, 0);
                    resolver.update(uri, done, null, null);
                    lastSavedUri = uri;
                    lastSavedMime = safeMime;
                } else {
                    File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    if (!dir.exists()) dir.mkdirs();
                    File outFile = new File(dir, safeName);
                    try (FileOutputStream fos = new FileOutputStream(outFile)) {
                        fos.write(bytes);
                        fos.flush();
                    }
                    Intent scanIntent = new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE);
                    scanIntent.setData(Uri.fromFile(outFile));
                    sendBroadcast(scanIntent);
                    lastSavedUri = Uri.fromFile(outFile);
                    lastSavedMime = safeMime;
                }

                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        Toast.makeText(MainActivity.this,
                                "Saved to Downloads/" + safeName, Toast.LENGTH_LONG).show();
                    }
                });
                return true;
            } catch (final Exception e) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        Toast.makeText(MainActivity.this,
                                "Save failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
                    }
                });
                return false;
            }
        }

        @JavascriptInterface
        public void openLastFile() {
            if (lastSavedUri == null) return;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Intent intent = new Intent(Intent.ACTION_VIEW);
                        intent.setDataAndType(lastSavedUri, lastSavedMime != null ? lastSavedMime : "*/*");
                        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(Intent.createChooser(intent, "Open document"));
                    } catch (Exception e) {
                        Toast.makeText(MainActivity.this, "No app found to open this file type.", Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }
    }

    /**
     * Minimal in-process HTTP/1.1 loopback asset server so WebAssembly, Web Workers,
     * and fetch() work natively inside Android WebView with ZERO external server.
     */
    private static class LocalAssetServer {
        private final AssetManager assets;
        private ServerSocket serverSocket;
        private volatile boolean running = false;

        LocalAssetServer(AssetManager assets) {
            this.assets = assets;
        }

        int start() throws IOException {
            serverSocket = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
            final int port = serverSocket.getLocalPort();
            running = true;

            Thread acceptThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    while (running) {
                        try {
                            final Socket client = serverSocket.accept();
                            new Thread(new Runnable() {
                                @Override
                                public void run() {
                                    handleClient(client);
                                }
                            }).start();
                        } catch (IOException e) {
                            if (!running) break;
                        }
                    }
                }
            }, "DocuSnapAssetServer");
            acceptThread.setDaemon(true);
            acceptThread.start();
            return port;
        }

        void stop() {
            running = false;
            if (serverSocket != null) {
                try {
                    serverSocket.close();
                } catch (IOException ignored) {}
            }
        }

        private void handleClient(Socket client) {
            try {
                client.setSoTimeout(15000);
                BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                String requestLine = reader.readLine();
                if (requestLine == null || requestLine.isEmpty()) return;

                // Drain headers
                String header;
                while ((header = reader.readLine()) != null && !header.isEmpty()) {
                    // ignore
                }

                String[] parts = requestLine.split(" ");
                if (parts.length < 2) return;
                String rawPath = parts[1];
                int q = rawPath.indexOf('?');
                if (q >= 0) rawPath = rawPath.substring(0, q);
                rawPath = URLDecoder.decode(rawPath, "UTF-8");
                if (rawPath.equals("/") || rawPath.isEmpty()) rawPath = "/index.html";
                if (rawPath.startsWith("/")) rawPath = rawPath.substring(1);

                // Prevent path traversal
                if (rawPath.contains("..")) {
                    sendStatus(client.getOutputStream(), "403 Forbidden", "text/plain", "Forbidden".getBytes(StandardCharsets.UTF_8));
                    return;
                }

                byte[] body;
                try (InputStream is = assets.open(rawPath)) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        bos.write(buf, 0, n);
                    }
                    body = bos.toByteArray();
                } catch (IOException notFound) {
                    sendStatus(client.getOutputStream(), "404 Not Found", "text/plain", "Not Found".getBytes(StandardCharsets.UTF_8));
                    return;
                }

                String mime = guessMime(rawPath);
                sendStatus(client.getOutputStream(), "200 OK", mime, body);
            } catch (Exception ignored) {
            } finally {
                try {
                    client.close();
                } catch (IOException ignored) {}
            }
        }

        private void sendStatus(OutputStream out, String status, String mime, byte[] body) throws IOException {
            String headers = "HTTP/1.1 " + status + "\r\n" +
                    "Content-Type: " + mime + "\r\n" +
                    "Content-Length: " + body.length + "\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Connection: close\r\n\r\n";
            out.write(headers.getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
        }

        private String guessMime(String path) {
            String low = path.toLowerCase();
            if (low.endsWith(".html") || low.endsWith(".htm")) return "text/html; charset=utf-8";
            if (low.endsWith(".js") || low.endsWith(".mjs")) return "application/javascript; charset=utf-8";
            if (low.endsWith(".css")) return "text/css; charset=utf-8";
            if (low.endsWith(".json")) return "application/json; charset=utf-8";
            if (low.endsWith(".svg")) return "image/svg+xml";
            if (low.endsWith(".png")) return "image/png";
            if (low.endsWith(".jpg") || low.endsWith(".jpeg")) return "image/jpeg";
            if (low.endsWith(".wasm")) return "application/wasm";
            // IMPORTANT: serve .gz as application/octet-stream with NO Content-Encoding header
            // because tesseract.js decompresses eng.traineddata.gz itself in JS.
            if (low.endsWith(".gz")) return "application/octet-stream";
            return "application/octet-stream";
        }
    }
}
