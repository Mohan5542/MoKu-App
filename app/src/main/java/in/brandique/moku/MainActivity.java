package in.brandique.moku;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import android.database.Cursor;
import android.provider.DocumentsContract;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;


import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * MoKu native shell.
 *
 * The whole app UI/logic lives in a single HTML bundle. The bundle that
 * ships inside the APK is the fallback; when an in-app update is accepted,
 * the new bundle is downloaded from the MoKu-App GitHub repo, verified by
 * SHA-256 in the web layer, saved to internal storage through the bridge,
 * and loaded on the next start — no reinstall needed (same model as the
 * Shaalix student app).
 */
public class MainActivity extends Activity {

    static volatile boolean isForeground = false;

    private WebView webView;
    private ValueCallback<Uri[]> fileCallback;
    private SharedPreferences prefs;

    private static final String BUNDLE_FILE = "bundle.html";
    private static final String PREF_BUNDLE_VERSION = "bundle_version";
    private static final String PREF_SECURE = "secure_screen";
    private static final int REQ_PERMISSIONS = 41;
    private static final int REQ_FILE = 42;
    private static final int REQ_STICKERS = 43;
    private static final int REQ_CALL_PERMISSIONS = 44;
    private String pendingInvite = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("moku", MODE_PRIVATE);
        if (prefs.getBoolean(PREF_SECURE, false)) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        createNotificationChannels();
        requestRuntimePermissions();
        pendingInvite = inviteCodeFromIntent(getIntent());
        startKeepAlive();

        webView = new WebView(this);
        webView.setBackgroundColor(0xFF10142A);
        getWindow().setStatusBarColor(0xFF10142A);
        getWindow().setNavigationBarColor(0xFF10142A);
        // Android 15 edge-to-edge: keep content below the status bar and
        // above the navigation bar, always.
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(0xFF10142A);
        root.addView(webView, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        int statusH = 0;
        int resId = getResources().getIdentifier(
                "status_bar_height", "dimen", "android");
        if (resId > 0) statusH = getResources().getDimensionPixelSize(resId);
        final int fallbackTop = statusH;
        root.setPadding(0, fallbackTop, 0, 0);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = fallbackTop, bottom = 0;
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(
                        android.view.WindowInsets.Type.systemBars());
                top = Math.max(bars.top, fallbackTop);
                bottom = bars.bottom;
            } else {
                top = Math.max(insets.getSystemWindowInsetTop(), fallbackTop);
                bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(0, top, 0, bottom);
            return insets;
        });
        setContentView(root);
        root.requestApplyInsets();

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE); // bundle updates must never be served stale
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setTextZoom(100);

        webView.addJavascriptInterface(new Bridge(), "MoKuNative");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(
                    WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if ("moku.app".equals(url.getHost())) {
                    try {
                        InputStream in = openBundle();
                        WebResourceResponse resp = new WebResourceResponse(
                                "text/html", "utf-8", in);
                        java.util.Map<String, String> headers =
                                new java.util.HashMap<>();
                        headers.put("Cache-Control", "no-store");
                        resp.setResponseHeaders(headers);
                        return resp;
                    } catch (Exception e) {
                        return new WebResourceResponse("text/plain", "utf-8",
                                new ByteArrayInputStream(
                                        "MoKu bundle missing".getBytes(StandardCharsets.UTF_8)));
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public boolean shouldOverrideUrlLoading(
                    WebView view, WebResourceRequest request) {
                String host = request.getUrl().getHost();
                if ("moku.app".equals(host)) return false;
                // External links (none in normal use) open in the browser.
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, request.getUrl()));
                } catch (Exception ignored) { }
                return true;
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view,
                    ValueCallback<Uri[]> callback,
                    FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                Intent intent = params.createIntent();
                try {
                    startActivityForResult(intent, REQ_FILE);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }

            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> request.grant(request.getResources()));
            }
        });

        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    this::handleBack);
        }

        webView.loadUrl("https://moku.app/");
        startNativeUpdateChecker();
    }

    private int updatePromptedFor = 0;

    /** Native update check, independent of the web bundle: every 60s the
     *  app itself asks the update server; a newer version shows an
     *  Install dialog right inside the app. No manual APK installs. */
    private void startNativeUpdateChecker() {
        new Thread(() -> {
            while (!isFinishing()) {
                try {
                    HttpURLConnection conn = (HttpURLConnection) new URL(
                            "https://raw.githubusercontent.com/Mohan5542/"
                            + "MoKu-App/main/app-updates/version.json?t="
                            + System.currentTimeMillis()).openConnection();
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(15000);
                    ByteArrayOutputStream data = new ByteArrayOutputStream();
                    try (InputStream in = conn.getInputStream()) {
                        byte[] buf = new byte[8192]; int n;
                        while ((n = in.read(buf)) > 0) data.write(buf, 0, n);
                    }
                    org.json.JSONObject info = new org.json.JSONObject(
                            data.toString("UTF-8"));
                    int apkVersion = info.optInt("apkVersion", 0);
                    String apkUrl = info.optString("apkUrl", "");
                    int mine = getPackageManager()
                            .getPackageInfo(getPackageName(), 0).versionCode;
                    if (apkVersion > mine && !apkUrl.isEmpty()
                            && updatePromptedFor != apkVersion) {
                        updatePromptedFor = apkVersion;
                        runOnUiThread(() -> {
                            if (isFinishing()) return;
                            new android.app.AlertDialog.Builder(this)
                                .setTitle("Update ready")
                                .setMessage("A new MoKu version is ready. "
                                    + "Tap Install and confirm on the "
                                    + "Android screen. Your chats, code "
                                    + "and stickers stay safe.")
                                .setPositiveButton("Install now",
                                    (d, w) -> new Bridge()
                                        .installApkUpdate(apkUrl))
                                .setNegativeButton("Later", null)
                                .show();
                        });
                    }
                } catch (Exception ignored) { }
                try { Thread.sleep(60000); }
                catch (InterruptedException e) { return; }
            }
        }).start();
    }

    private String inviteCodeFromIntent(Intent intent) {
        try {
            Uri data = intent == null ? null : intent.getData();
            if (data != null && "moku".equals(data.getScheme())
                    && "invite".equals(data.getHost())) {
                String code = data.getLastPathSegment();
                if (code != null && !code.isEmpty())
                    return code.toUpperCase();
            }
        } catch (Exception ignored) { }
        return null;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String code = inviteCodeFromIntent(intent);
        if (code != null) {
            pendingInvite = code;
            if (webView != null) {
                webView.evaluateJavascript(
                        "window.__mokuInvite && window.__mokuInvite("
                                + JSONObject.quote(code) + ")", null);
                pendingInvite = null;
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
            String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions,
                grantResults);
        if (requestCode == REQ_CALL_PERMISSIONS) {
            boolean granted = grantResults.length > 0;
            for (int r : grantResults)
                if (r != PackageManager.PERMISSION_GRANTED) granted = false;
            if (webView != null) webView.evaluateJavascript(
                    "window.__mokuPermResult && window.__mokuPermResult("
                            + granted + ")", null);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        isForeground = true;
    }

    @Override
    protected void onPause() {
        isForeground = false;
        super.onPause();
    }

    private InputStream openBundle() throws Exception {
        File updated = new File(getFilesDir(), BUNDLE_FILE);
        if (updated.exists() && updated.length() > 1000) {
            return new FileInputStream(updated);
        }
        return getAssets().open(BUNDLE_FILE);
    }

    private void handleBack() {
        if (webView == null) { finish(); return; }
        webView.evaluateJavascript(
                "(window.__mokuBack && window.__mokuBack()) ? '1' : '0'",
                value -> {
                    if (!"\"1\"".equals(value)) finish();
                });
    }

    @Override
    public void onBackPressed() {
        // Always route through the web layer first: chat -> chats list,
        // settings -> home, panels/modals close. The app only closes
        // from the home screen.
        handleBack();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_STICKERS && resultCode == RESULT_OK
                && data != null && data.getData() != null) {
            Uri treeUri = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(treeUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) { }
            new Thread(() -> importStickersFromTree(treeUri),
                    "moku-sticker-import").start();
            return;
        }
        if (requestCode == REQ_FILE && fileCallback != null) {
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                result = new Uri[]{data.getData()};
            }
            fileCallback.onReceiveValue(result);
            fileCallback = null;
        }
    }

    /**
     * Imports every sticker image from the folder the user picks (normally
     * Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Stickers) and
     * hands them to the web layer in batches. WhatsApp's private in-app
     * sticker packs are not readable by other apps on Android; the Media
     * folder holds all received/saved stickers as .webp files.
     */
    private void importStickersFromTree(Uri treeUri) {
        int[] total = {0};
        JSONArray batch = new JSONArray();
        try {
            String rootId = DocumentsContract.getTreeDocumentId(treeUri);
            walkStickerFolder(treeUri, rootId, 0, batch, total);
        } catch (Exception ignored) { }
        if (batch.length() > 0) sendStickerBatch(batch);
        final int count = total[0];
        runOnUiThread(() -> {
            if (webView != null) webView.evaluateJavascript(
                    "window.__mokuStickerImportDone && "
                            + "window.__mokuStickerImportDone(" + count + ")",
                    null);
        });
    }

    private void walkStickerFolder(Uri treeUri, String docId, int depth,
                                   JSONArray batch, int[] total) {
        if (depth > 4 || total[0] >= 600) return;
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, docId);
        String[] cols = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE };
        try (Cursor cursor = getContentResolver().query(
                children, cols, null, null, null)) {
            if (cursor == null) return;
            while (cursor.moveToNext() && total[0] < 600) {
                String childId = cursor.getString(0);
                String name = cursor.getString(1);
                String mime = cursor.getString(2);
                if (mime == null) continue;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    walkStickerFolder(treeUri, childId, depth + 1, batch, total);
                } else if (mime.startsWith("image/")) {
                    Uri fileUri = DocumentsContract.buildDocumentUriUsingTree(
                            treeUri, childId);
                    byte[] bytes = readCapped(fileUri, 800 * 1024);
                    if (bytes == null || bytes.length == 0) continue;
                    JSONObject item = new JSONObject();
                    item.put("name", name == null ? "sticker.webp" : name);
                    item.put("dataUrl", "data:" + mime + ";base64,"
                            + Base64.encodeToString(bytes, Base64.NO_WRAP));
                    batch.put(item);
                    total[0]++;
                    if (batch.length() >= 20) {
                        sendStickerBatch(batch);
                        // clear batch in place
                        while (batch.length() > 0) batch.remove(0);
                    }
                }
            }
        } catch (Exception ignored) { }
    }

    private byte[] readCapped(Uri uri, int cap) {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > cap) return null;
            }
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private void sendStickerBatch(JSONArray batch) {
        final String json = batch.toString();
        runOnUiThread(() -> {
            if (webView != null) webView.evaluateJavascript(
                    "window.__mokuStickerBatch && window.__mokuStickerBatch("
                            + JSONObject.quote(json) + ")", null);
        });
    }

    private void requestRuntimePermissions() {
        List<String> needed = new ArrayList<>();
        String[] wanted = Build.VERSION.SDK_INT >= 33
                ? new String[]{Manifest.permission.RECORD_AUDIO,
                        Manifest.permission.CAMERA,
                        Manifest.permission.POST_NOTIFICATIONS}
                : new String[]{Manifest.permission.RECORD_AUDIO,
                        Manifest.permission.CAMERA};
        for (String p : wanted) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                needed.add(p);
            }
        }
        if (!needed.isEmpty()) {
            requestPermissions(needed.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    private void startKeepAlive() {
        try {
            Intent svc = new Intent(this, KeepAliveService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
        } catch (Exception ignored) { }
    }

    private void createNotificationChannels() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(
                KeepAliveService.CHANNEL_ID, "MoKu connection",
                NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel(
                "moku_messages", "MoKu messages",
                NotificationManager.IMPORTANCE_HIGH));
    }

    /** Bridge callable from the bundle as window.MoKuNative. */
    public class Bridge {
        @JavascriptInterface
        public String getBundleVersion() {
            return prefs.getString(PREF_BUNDLE_VERSION, "1.0.0");
        }

        @JavascriptInterface
        public boolean saveBundle(String html, String version) {
            try {
                if (html == null || html.length() < 1000) return false;
                File tmp = new File(getFilesDir(), BUNDLE_FILE + ".tmp");
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    out.write(html.getBytes(StandardCharsets.UTF_8));
                }
                File dest = new File(getFilesDir(), BUNDLE_FILE);
                if (dest.exists() && !dest.delete()) return false;
                if (!tmp.renameTo(dest)) return false;
                prefs.edit().putString(PREF_BUNDLE_VERSION, version).apply();
                runOnUiThread(() -> {
                    if (webView != null) webView.clearCache(true);
                });
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public void reloadApp() {
            runOnUiThread(() -> {
                if (webView != null) {
                    webView.clearCache(true);
                    webView.loadUrl("https://moku.app/?v="
                            + System.currentTimeMillis());
                }
            });
        }

        @JavascriptInterface
        public void setSecure(boolean on) {
            prefs.edit().putBoolean(PREF_SECURE, on).apply();
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(
                        WindowManager.LayoutParams.FLAG_SECURE);
                else getWindow().clearFlags(
                        WindowManager.LayoutParams.FLAG_SECURE);
            });
        }

        @JavascriptInterface
        public void shareText(String text) {
            runOnUiThread(() -> {
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("text/plain");
                send.putExtra(Intent.EXTRA_TEXT, text);
                startActivity(Intent.createChooser(send, "Share MoKu code"));
            });
        }

        @JavascriptInterface
        public void notify(String title, String body) {
            try {
                NotificationManager nm = (NotificationManager)
                        getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm == null) return;
                android.app.PendingIntent pi = android.app.PendingIntent
                        .getActivity(MainActivity.this, 0,
                                new Intent(MainActivity.this, MainActivity.class),
                                android.app.PendingIntent.FLAG_UPDATE_CURRENT
                                        | android.app.PendingIntent.FLAG_IMMUTABLE);
                android.app.Notification n =
                        new android.app.Notification.Builder(MainActivity.this, "moku_messages")
                                .setSmallIcon(R.drawable.ic_launcher)
                                .setContentTitle(title)
                                .setContentText(body)
                                .setAutoCancel(true)
                                .setContentIntent(pi)
                                .setDefaults(android.app.Notification.DEFAULT_SOUND
                                        | android.app.Notification.DEFAULT_VIBRATE)
                                .build();
                nm.notify((int) (System.currentTimeMillis() % 100000), n);
            } catch (Exception ignored) { }
        }

        @JavascriptInterface
        public void notifyGrouped(String title, String body, String key) {
            NotifyHelper.postGrouped(MainActivity.this, title, body, key);
        }

        @JavascriptInterface
        public void clearNotifications(String key) {
            NotifyHelper.clear(MainActivity.this, key);
        }

        @JavascriptInterface
        public void setPeerNames(String json) {
            prefs.edit().putString("peer_names", json).apply();
        }

        @JavascriptInterface
        public void setNotifyTopic(String topic) {
            prefs.edit().putString(
                    KeepAliveService.PREF_NOTIFY_TOPIC, topic).apply();
            startKeepAlive();
        }

        @JavascriptInterface
        public void setNotificationsEnabled(boolean on) {
            prefs.edit().putBoolean(
                    KeepAliveService.PREF_NOTIFICATIONS, on).apply();
        }

        @JavascriptInterface
        public void importStickers() {
            runOnUiThread(() -> {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                try {
                    Uri initial = DocumentsContract.buildDocumentUri(
                            "com.android.externalstorage.documents",
                            "primary:Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Stickers");
                    intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial);
                } catch (Exception ignored) { }
                try {
                    startActivityForResult(intent, REQ_STICKERS);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this,
                            "Folder picker not available",
                            Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void setMutedCodes(String json) {
            prefs.edit().putString("muted_codes", json).apply();
        }

        @JavascriptInterface
        public int getApkVersion() {
            try {
                return getPackageManager()
                        .getPackageInfo(getPackageName(), 0).versionCode;
            } catch (Exception e) {
                return 0;
            }
        }

        /**
         * Self-update: download the new APK (base64 text in the repo, since
         * the publish channel is text-only), decode it, and open the Android
         * installer. Android always asks the user to tap Install once for
         * security — everything else is automatic, inside the app.
         */
        @JavascriptInterface
        public void installApkUpdate(String url) {
            new Thread(() -> {
                try {
                    if (android.os.Build.VERSION.SDK_INT >= 26
                            && !getPackageManager()
                                    .canRequestPackageInstalls()) {
                        Intent settings = new Intent(
                                android.provider.Settings
                                        .ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + getPackageName()));
                        settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(settings);
                        return;
                    }
                    HttpURLConnection conn = (HttpURLConnection)
                            new URL(url).openConnection();
                    conn.setConnectTimeout(20000);
                    conn.setReadTimeout(60000);
                    ByteArrayOutputStream data = new ByteArrayOutputStream();
                    try (InputStream in = conn.getInputStream()) {
                        byte[] buf = new byte[32768];
                        int n;
                        while ((n = in.read(buf)) > 0) data.write(buf, 0, n);
                    }
                    String b64 = data.toString("UTF-8")
                            .replaceAll("\\s", "");
                    byte[] apk = Base64.decode(b64, Base64.DEFAULT);
                    File out = new File(getCacheDir(), "moku-update.apk");
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        fos.write(apk);
                    }
                    Uri uri = Uri.parse("content://in.brandique.moku"
                            + ".fileprovider/moku-update.apk");
                    Intent install = new Intent(Intent.ACTION_VIEW);
                    install.setDataAndType(uri,
                            "application/vnd.android.package-archive");
                    install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(install);
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this,
                            "Update download failed, will retry",
                            Toast.LENGTH_SHORT).show());
                }
            }, "moku-self-update").start();
        }

        @JavascriptInterface
        public String getPendingInvite() {
            String code = pendingInvite;
            pendingInvite = null;
            return code == null ? "" : code;
        }

        @JavascriptInterface
        public void requestCallPermissions(boolean video) {
            runOnUiThread(() -> {
                java.util.List<String> needed = new ArrayList<>();
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED)
                    needed.add(Manifest.permission.RECORD_AUDIO);
                if (video && checkSelfPermission(Manifest.permission.CAMERA)
                        != PackageManager.PERMISSION_GRANTED)
                    needed.add(Manifest.permission.CAMERA);
                if (needed.isEmpty()) {
                    if (webView != null) webView.evaluateJavascript(
                            "window.__mokuPermResult && "
                                    + "window.__mokuPermResult(true)", null);
                } else {
                    requestPermissions(
                            needed.toArray(new String[0]),
                            REQ_CALL_PERMISSIONS);
                }
            });
        }

        @JavascriptInterface
        public void setMyCode(String code) {
            prefs.edit().putString("my_code", code).apply();
        }

        @JavascriptInterface
        public void toast(String msg) {
            runOnUiThread(() -> Toast.makeText(
                    MainActivity.this, msg, Toast.LENGTH_SHORT).show());
        }
    }
}
