package org.gipsythesheller.dctm;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.FileProvider;
import androidx.webkit.WebViewAssetLoader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * DCTM Android WebView shell.
 *
 * Loads the bundled static site from app assets through WebViewAssetLoader
 * (https://appassets.androidplatform.net/) so relative paths, IndexedDB and
 * fetch() behave exactly like the GitHub Pages origin. Exposes a tiny native
 * bridge (DctmAndroid) for Wi-Fi/network type, foreground/network callbacks and
 * system share of overlay JSON (QQ / WeChat / mail etc.).
 */
public class MainActivity extends Activity {
    private static final String APP_HOST = "appassets.androidplatform.net";
    private static final String START_URL = "https://appassets.androidplatform.net/dctm/index.html";
    private static final int FILE_CHOOSER_REQUEST = 1001;
    private static final String PDF_DIR = "pdfs";
    private static final String PDF_INDEX = "index.json";
    private static final String PDF_PREFS = "dctm_pdfs";
    private static final String PREF_PENDING_PDF = "pending_open_id";
    private static final Object PDF_LOCK = new Object();

    private WebView webView;
    private WebViewAssetLoader assetLoader;
    private WebHotUpdateManager hotUpdateManager;
    private ValueCallback<Uri[]> filePathCallback;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;
    private boolean resumed = false;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        hotUpdateManager = new WebHotUpdateManager(this);

        // Custom root path handler: serves bundled assets and resolves directory
        // URLs (/dctm/, /dctm/maintain/, /) to index.html. The stock
        // AssetsPathHandler returns an invalid empty response for directories,
        // which WebView reports as net::ERR_INVALID_RESPONSE.
        assetLoader = new WebViewAssetLoader.Builder()
                .setDomain(APP_HOST)
                .addPathHandler("/", this::serveAsset)
                .build();

        webView = new WebView(this);
        webView.setBackgroundColor(0xFFFFFFFF);
        webView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

        FrameLayout root = new FrameLayout(this);
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        // Honor <meta name="viewport" content="width=device-width"> so phone
        // portrait CSS breakpoints fire instead of WebView's desktop fallback.
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setSupportMultipleWindows(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        settings.setUserAgentString(settings.getUserAgentString() + " DCTMAndroid/" + BuildConfig.VERSION_NAME);

        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true);
        }

        webView.addJavascriptInterface(new DctmBridge(), "DctmAndroid");
        webView.setWebViewClient(new DctmWebViewClient());
        webView.setWebChromeClient(new DctmChromeClient());
        webView.setDownloadListener((url, userAgent, contentDisposition, mimetype, contentLength) -> {
            if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                openExternal(Uri.parse(url));
            }
        });

        connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);

        // If launched to open/share a PDF, copy it into app data before loading
        // the WebView so the page can immediately surface it in "我的".
        handlePdfIntent(getIntent());

        boolean restored = false;
        if (savedInstanceState != null) {
            restored = webView.restoreState(savedInstanceState) != null;
        }
        if (!restored) {
            webView.loadUrl(START_URL);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handlePdfIntent(intent);
        if (webView != null) {
            webView.post(() -> {
                if (webView != null) {
                    webView.evaluateJavascript("window.dctmOnPdfOpened && window.dctmOnPdfOpened();", null);
                }
            });
        }
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        if (webView != null) {
            webView.saveState(outState);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (connectivityManager != null && networkCallback == null) {
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(@NonNull Network network) {
                    notifyWeb("onNetworkChange");
                }

                @Override
                public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities caps) {
                    notifyWeb("onNetworkChange");
                }

                @Override
                public void onLost(@NonNull Network network) {
                    notifyWeb("onNetworkChange");
                }
            };
            try {
                connectivityManager.registerDefaultNetworkCallback(networkCallback);
            } catch (Exception e) {
                networkCallback = null;
            }
        }
        notifyWeb("onForeground");
    }

    @Override
    protected void onPause() {
        resumed = false;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (connectivityManager != null && networkCallback != null) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback);
            } catch (Exception ignored) {
                // ignore
            }
            networkCallback = null;
        }
        if (webView != null) {
            webView.removeJavascriptInterface("DctmAndroid");
            if (webView.getParent() instanceof ViewGroup) {
                ((ViewGroup) webView.getParent()).removeView(webView);
            }
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == FILE_CHOOSER_REQUEST) {
            if (filePathCallback == null) {
                return;
            }
            Uri[] results = null;
            if (resultCode == Activity.RESULT_OK && data != null) {
                ClipData clipData = data.getClipData();
                if (clipData != null && clipData.getItemCount() > 0) {
                    results = new Uri[clipData.getItemCount()];
                    for (int i = 0; i < clipData.getItemCount(); i++) {
                        results[i] = clipData.getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    private void notifyWeb(final String method) {
        if (!resumed || webView == null) {
            return;
        }
        if (!"onForeground".equals(method) && !"onNetworkChange".equals(method)) {
            return;
        }
        final WebView target = webView;
        target.post(() -> {
            if (webView == null) {
                return;
            }
            String js = "(function(){" +
                    "var o=window.DctmOffline;if(o&&typeof o." + method + "==='function'){o." + method + "();}" +
                    "var h=window.DctmHotUpdate;" +
                    "if(h&&typeof h." + method + "==='function'){h." + method + "();}" +
                    "})();";
            target.evaluateJavascript(js, null);
        });
    }

    /**
     * Serve a bundled asset for https://appassets.androidplatform.net/<path>.
     * Directory paths (empty or ending with '/') resolve to index.html.
     */
    @NonNull
    private WebResourceResponse serveAsset(@Nullable String rawPath) {
        String path = rawPath == null ? "" : rawPath;
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        if (path.isEmpty() || path.endsWith("/")) {
            path = path + "index.html";
        }
        if (path.contains("..")) {
            return notFoundResponse(path);
        }
        // Active web hot-update version overrides bundled assets; any missing
        // file transparently falls back to the APK baseline.
        if (hotUpdateManager != null) {
            File hot = hotUpdateManager.findHotFile(path);
            if (hot != null) {
                try {
                    return assetResponse(path, new FileInputStream(hot));
                } catch (IOException ignored) {
                    // fall back to bundled asset
                }
            }
        }
        try {
            return assetResponse(path, getAssets().open(path));
        } catch (IOException e) {
            return notFoundResponse(path);
        }
    }

    @NonNull
    private WebResourceResponse assetResponse(String path, InputStream is) {
        String mime = guessMimeType(path);
        String encoding = isTextMime(mime) ? "utf-8" : null;
        String lower = path.toLowerCase(Locale.ROOT);
        Map<String, String> headers = new HashMap<>();
        if (lower.endsWith(".html") || lower.endsWith(".js") || lower.endsWith(".css")
                || lower.endsWith(".json") || lower.endsWith(".jsonl")) {
            // Ensure location.reload() after a hot update reads fresh files.
            headers.put("Cache-Control", "no-cache");
        }
        return new WebResourceResponse(mime, encoding, 200, "OK", headers, is);
    }

    @NonNull
    private WebResourceResponse notFoundResponse(String path) {
        byte[] body = ("Not found: " + path).getBytes(StandardCharsets.UTF_8);
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-store");
        return new WebResourceResponse(
                "text/plain",
                "utf-8",
                404,
                "Not Found",
                headers,
                new ByteArrayInputStream(body));
    }

    private static String guessMimeType(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        int q = lower.indexOf('?');
        if (q >= 0) {
            lower = lower.substring(0, q);
        }
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html";
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "application/javascript";
        if (lower.endsWith(".css")) return "text/css";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".jsonl")) return "application/x-ndjson";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".ico")) return "image/x-icon";
        if (lower.endsWith(".wasm")) return "application/wasm";
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".xml")) return "application/xml";
        if (lower.endsWith(".woff")) return "font/woff";
        if (lower.endsWith(".woff2")) return "font/woff2";
        if (lower.endsWith(".ttf")) return "font/ttf";
        if (lower.endsWith(".txt") || lower.endsWith(".c") || lower.endsWith(".md") || lower.endsWith(".csv")) {
            return "text/plain";
        }
        if (lower.endsWith(".map")) return "application/json";
        return "application/octet-stream";
    }

    private static boolean isTextMime(String mime) {
        if (mime.startsWith("text/")) return true;
        return "application/javascript".equals(mime)
                || "application/json".equals(mime)
                || "application/x-ndjson".equals(mime)
                || "application/xml".equals(mime)
                || "image/svg+xml".equals(mime);
    }

    private void openExternal(Uri uri) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (ActivityNotFoundException ignored) {
            // no app can handle this link
        }
    }

    private String currentNetworkType() {
        if (connectivityManager == null) {
            return "unknown";
        }
        try {
            Network active = connectivityManager.getActiveNetwork();
            if (active == null) {
                return "none";
            }
            NetworkCapabilities caps = connectivityManager.getNetworkCapabilities(active);
            if (caps == null) {
                return "none";
            }
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                return "none";
            }
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return "wifi";
            }
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                return "ethernet";
            }
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                return "cellular";
            }
            return "other";
        } catch (Exception e) {
            return "unknown";
        }
    }

    /* ---------- local PDF library (app private filesDir/pdfs) ---------- */

    private File pdfDir() {
        File dir = new File(getFilesDir(), PDF_DIR);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    private File pdfIndexFile() {
        return new File(pdfDir(), PDF_INDEX);
    }

    private static byte[] readAllBytes(File file) throws IOException {
        try (FileInputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static String readTextFile(File file) throws IOException {
        return new String(readAllBytes(file), StandardCharsets.UTF_8);
    }

    private JSONArray readPdfIndexLocked() {
        try {
            File f = pdfIndexFile();
            if (!f.exists()) {
                return new JSONArray();
            }
            return new JSONArray(readTextFile(f));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private void writePdfIndexLocked(JSONArray arr) {
        try {
            File dir = pdfDir();
            File tmp = new File(dir, "index.json.tmp");
            File f = pdfIndexFile();
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (f.exists()) {
                f.delete();
            }
            tmp.renameTo(f);
        } catch (Exception ignored) {
            // keep previous index on failure
        }
    }

    private static JSONObject findPdfById(JSONArray arr, String id) {
        if (arr == null || id == null) {
            return null;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id.equals(o.optString("id"))) {
                return o;
            }
        }
        return null;
    }

    private static String sanitizePdfName(String name) {
        String s = name == null ? "" : name.trim();
        s = s.replaceAll("[\\\\/:*?\"<>|]+", "_");
        if (s.isEmpty()) {
            s = "document.pdf";
        }
        if (s.length() > 140) {
            s = s.substring(0, 140);
        }
        return s;
    }

    private static String stripPdfExtension(String name) {
        String s = name == null ? "" : name.trim();
        if (s.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
            s = s.substring(0, s.length() - 4);
        }
        s = s.trim();
        return s.isEmpty() ? "document" : s;
    }

    private static String sanitizePdfId(String id) {
        String s = id == null ? "" : id.trim();
        if (s.isEmpty() || s.contains("/") || s.contains("\\") || s.contains("..")) {
            return "";
        }
        return s;
    }

    private JSONArray readLivePdfIndexLocked() {
        JSONArray arr = readPdfIndexLocked();
        JSONArray out = new JSONArray();
        boolean changed = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                changed = true;
                continue;
            }
            String id = sanitizePdfId(o.optString("id"));
            if (id.isEmpty() || !new File(pdfDir(), id + ".pdf").exists()) {
                changed = true;
                continue;
            }
            out.put(o);
        }
        if (changed) {
            writePdfIndexLocked(out);
        }
        return out;
    }

    private String queryDisplayName(Uri uri) {
        String fallback = uri.getLastPathSegment() != null ? uri.getLastPathSegment() : "document.pdf";
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String v = cursor.getString(idx);
                    if (v != null && !v.trim().isEmpty()) {
                        return v;
                    }
                }
            }
        } catch (Exception ignored) {
            // fall back to last path segment
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Exception ignored) {
                    // ignore
                }
            }
        }
        return fallback;
    }

    private String savePdfFromUri(Uri uri, String displayName) {
        InputStream in = null;
        File outFile = null;
        try {
            ContentResolver resolver = getContentResolver();
            in = resolver.openInputStream(uri);
            if (in == null) {
                return null;
            }
            synchronized (PDF_LOCK) {
                JSONArray arr = readLivePdfIndexLocked();
                String safeName = sanitizePdfName(displayName);
                // Peek dedupe needs the size, so write to a temp file within the lock.
                String id = "pdf-" + UUID.randomUUID().toString();
                outFile = new File(pdfDir(), id + ".pdf");
                long total = 0;
                byte[] buf = new byte[64 * 1024];
                try (FileOutputStream fos = new FileOutputStream(outFile)) {
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                        total += n;
                    }
                }
                if (total <= 0) {
                    outFile.delete();
                    return null;
                }
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null && safeName.equals(o.optString("originalName")) && o.optLong("size") == total) {
                        outFile.delete();
                        return o.optString("id");
                    }
                }
                String now = Instant.now().toString();
                JSONObject meta = new JSONObject();
                meta.put("id", id);
                meta.put("title", stripPdfExtension(safeName));
                meta.put("originalName", safeName);
                meta.put("size", total);
                meta.put("addedAt", now);
                meta.put("updatedAt", now);
                JSONArray next = new JSONArray();
                next.put(meta);
                for (int i = 0; i < arr.length(); i++) {
                    next.put(arr.get(i));
                }
                writePdfIndexLocked(next);
                return id;
            }
        } catch (Exception e) {
            if (outFile != null && outFile.exists()) {
                outFile.delete();
            }
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Exception ignored) {
                    // ignore
                }
            }
        }
    }

    private void handlePdfIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        Uri uri = null;
        if (Intent.ACTION_VIEW.equals(action)) {
            uri = intent.getData();
        } else if (Intent.ACTION_SEND.equals(action)) {
            String type = intent.getType();
            if (type != null && type.toLowerCase(Locale.ROOT).contains("pdf")) {
                uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            }
            if (uri == null) {
                uri = intent.getData();
            }
        }
        if (uri == null) {
            return;
        }
        String displayName = queryDisplayName(uri);
        String id = savePdfFromUri(uri, displayName);
        if (id != null && !id.isEmpty()) {
            SharedPreferences prefs = getSharedPreferences(PDF_PREFS, MODE_PRIVATE);
            prefs.edit().putString(PREF_PENDING_PDF, id).apply();
        }
        // Prevent re-importing the same intent on activity recreation.
        intent.setAction(null);
        intent.setData(null);
        intent.removeExtra(Intent.EXTRA_STREAM);
    }

    private static String sanitizeFilename(String name) {
        String s = name == null ? "" : name.trim();
        s = s.replaceAll("[\\\\/:*?\"<>|]+", "_");
        if (s.isEmpty()) {
            s = "dctm-overlay.json";
        }
        if (s.length() > 90) {
            s = s.substring(0, 90);
        }
        return s;
    }

    private class DctmWebViewClient extends WebViewClient {
        @Nullable
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            return assetLoader.shouldInterceptRequest(request.getUrl());
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
            String host = uri.getHost();
            if (("https".equals(scheme) || "http".equals(scheme)) && APP_HOST.equals(host)) {
                return false;
            }
            if ("http".equals(scheme) || "https".equals(scheme) || "mailto".equals(scheme) || "tel".equals(scheme)) {
                openExternal(uri);
                return true;
            }
            return true;
        }
    }

    private class DctmChromeClient extends WebChromeClient {
        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
            if (filePathCallback != null) {
                filePathCallback.onReceiveValue(null);
            }
            filePathCallback = callback;
            Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            if (params != null && params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            }
            try {
                MainActivity.this.startActivityForResult(Intent.createChooser(intent, "选择文件"), FILE_CHOOSER_REQUEST);
                return true;
            } catch (ActivityNotFoundException e) {
                filePathCallback = null;
                return false;
            }
        }
    }

    private class DctmBridge {
        @JavascriptInterface
        public boolean isNativeApp() {
            return true;
        }

        @JavascriptInterface
        public String getAppVersion() {
            return BuildConfig.VERSION_NAME;
        }

        @JavascriptInterface
        public String getNetworkType() {
            return currentNetworkType();
        }

        @JavascriptInterface
        public String getHotUpdateStatus() {
            return hotUpdateManager.getStatusJson();
        }

        @JavascriptInterface
        public boolean startHotUpdateCheck() {
            return hotUpdateManager.startCheck();
        }

        @JavascriptInterface
        public boolean resetHotUpdate() {
            return hotUpdateManager.reset();
        }

        /**
         * Write the overlay JSON to cache/share and open Android's system share
         * sheet (ACTION_SEND chooser) so the user can send it via QQ, WeChat,
         * email or any other installed app.
         */
        @JavascriptInterface
        public boolean shareJson(String filename, String json) {
            try {
                final File dir = new File(getCacheDir(), "share");
                if (!dir.exists() && !dir.mkdirs()) {
                    return false;
                }
                final String safeName = sanitizeFilename(filename);
                final File outFile = new File(dir, safeName);
                try (FileOutputStream fos = new FileOutputStream(outFile)) {
                    fos.write((json == null ? "" : json).getBytes(StandardCharsets.UTF_8));
                }
                final Uri uri = FileProvider.getUriForFile(
                        MainActivity.this,
                        getPackageName() + ".fileprovider",
                        outFile);
                final Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("*/*");
                send.putExtra(Intent.EXTRA_STREAM, uri);
                send.putExtra(Intent.EXTRA_SUBJECT, safeName);
                send.putExtra(Intent.EXTRA_TITLE, safeName);
                send.putExtra(Intent.EXTRA_TEXT, "DCTM overlay JSON: " + safeName);
                send.setClipData(ClipData.newUri(getContentResolver(), safeName, uri));
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                runOnUiThread(() -> {
                    try {
                        Intent chooser = Intent.createChooser(send, "分享 DCTM overlay JSON");
                        startActivity(chooser);
                    } catch (ActivityNotFoundException ignored) {
                        // no share target installed (unlikely on Android)
                    }
                });
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** JSON array of saved PDF metadata (newest first). */
        @JavascriptInterface
        public String listPdfs() {
            synchronized (PDF_LOCK) {
                return readLivePdfIndexLocked().toString();
            }
        }

        /**
         * Copy a PDF chosen in the web page into app data (filesDir/pdfs/).
         * Returns the saved metadata JSON (with "created": true/false) or "".
         */
        @JavascriptInterface
        public String importPdfBase64(String name, String base64) {
            synchronized (PDF_LOCK) {
                try {
                    byte[] bytes = Base64.decode(base64 == null ? "" : base64, Base64.DEFAULT);
                    if (bytes.length == 0) {
                        return "";
                    }
                    String safeName = sanitizePdfName(name);
                    JSONArray arr = readLivePdfIndexLocked();
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o != null && safeName.equals(o.optString("originalName")) && o.optLong("size") == bytes.length) {
                            JSONObject copy = new JSONObject(o.toString());
                            copy.put("created", false);
                            return copy.toString();
                        }
                    }
                    String id = "pdf-" + UUID.randomUUID().toString();
                    File file = new File(pdfDir(), id + ".pdf");
                    try (FileOutputStream fos = new FileOutputStream(file)) {
                        fos.write(bytes);
                    }
                    String now = Instant.now().toString();
                    JSONObject meta = new JSONObject();
                    meta.put("id", id);
                    meta.put("title", stripPdfExtension(safeName));
                    meta.put("originalName", safeName);
                    meta.put("size", bytes.length);
                    meta.put("addedAt", now);
                    meta.put("updatedAt", now);
                    JSONArray next = new JSONArray();
                    next.put(meta);
                    for (int i = 0; i < arr.length(); i++) {
                        next.put(arr.get(i));
                    }
                    writePdfIndexLocked(next);
                    JSONObject copy = new JSONObject(meta.toString());
                    copy.put("created", true);
                    return copy.toString();
                } catch (Exception e) {
                    return "";
                }
            }
        }

        /** Base64 content of a saved PDF, or "" if missing. */
        @JavascriptInterface
        public String readPdfBase64(String id) {
            try {
                String sid = sanitizePdfId(id);
                if (sid.isEmpty()) {
                    return "";
                }
                File file = new File(pdfDir(), sid + ".pdf");
                if (!file.exists()) {
                    return "";
                }
                byte[] bytes = readAllBytes(file);
                return Base64.encodeToString(bytes, Base64.NO_WRAP);
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public boolean deletePdf(String id) {
            synchronized (PDF_LOCK) {
                String sid = sanitizePdfId(id);
                if (sid.isEmpty()) {
                    return false;
                }
                JSONArray arr = readPdfIndexLocked();
                JSONArray next = new JSONArray();
                boolean removed = false;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) {
                        continue;
                    }
                    if (sid.equals(o.optString("id"))) {
                        removed = true;
                        continue;
                    }
                    next.put(o);
                }
                if (!removed) {
                    return false;
                }
                writePdfIndexLocked(next);
                File file = new File(pdfDir(), sid + ".pdf");
                if (file.exists()) {
                    file.delete();
                }
                return true;
            }
        }

        @JavascriptInterface
        public String renamePdf(String id, String title) {
            synchronized (PDF_LOCK) {
                String sid = sanitizePdfId(id);
                String nextTitle = title == null ? "" : title.trim();
                if (sid.isEmpty() || nextTitle.isEmpty()) {
                    return "";
                }
                JSONArray arr = readPdfIndexLocked();
                JSONObject target = findPdfById(arr, sid);
                if (target == null) {
                    return "";
                }
                try {
                    target.put("title", nextTitle);
                    target.put("updatedAt", Instant.now().toString());
                    writePdfIndexLocked(arr);
                    return target.toString();
                } catch (Exception e) {
                    return "";
                }
            }
        }

        /** Returns (and clears) the most recently opened/share-received PDF. */
        @JavascriptInterface
        public String consumePendingOpenPdf() {
            SharedPreferences prefs = getSharedPreferences(PDF_PREFS, MODE_PRIVATE);
            String id = prefs.getString(PREF_PENDING_PDF, "");
            if (id == null || id.isEmpty()) {
                return "";
            }
            prefs.edit().remove(PREF_PENDING_PDF).apply();
            synchronized (PDF_LOCK) {
                JSONObject target = findPdfById(readLivePdfIndexLocked(), sanitizePdfId(id));
                return target != null ? target.toString() : "";
            }
        }
    }
}
