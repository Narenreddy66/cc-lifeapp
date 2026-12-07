package com.lifescc.erp;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.DownloadManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.CallLog;
import android.util.Base64;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

/**
 * LIFE ERP — Android wrapper for the LIFE mobile app Web Page.
 * The app itself is the portal page; every change saved there reaches this app instantly.
 * This shell adds: phone back/swipe handled by the page (popups first), screen lock,
 * camera / mic / location, call dialing + call-log timing, image sharing, notifications.
 */
public class MainActivity extends AppCompatActivity {

    private static final int FILE_CHOOSER = 1001;
    private static final int PERMS = 1002;
    private static final long RELOCK_MS = 60_000L;
    private static final String CHANNEL = "life_erp";

    private WebView web;
    private View lockView;
    private ValueCallback<Uri[]> fileCb;
    private String startUrl, host;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private boolean unlocked = false;
    private long bgSince = 0;

    // call in progress (started from the app)
    private String callId = null, callTel = null;
    private long callStart = 0;
    private boolean callLeft = false;
    private int noticeId = 100;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        startUrl = getString(R.string.start_url);
        host = getString(R.string.app_host);

        web = findViewById(R.id.web);
        lockView = findViewById(R.id.lock);
        findViewById(R.id.unlock).setOnClickListener(v -> askUnlock());

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setGeolocationEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setAllowFileAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setUserAgentString(s.getUserAgentString() + " LIFEERPApp/1.3");

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(web, true);

        web.addJavascriptInterface(new Bridge(), "LifeApp");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                return handleUrl(req.getUrl().toString());
            }

            @SuppressWarnings("deprecation")
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return handleUrl(url);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                CookieManager.getInstance().flush();
                setBg(false);
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                callback.invoke(origin, true, false);
            }

            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                ui.post(() -> {
                    try { request.grant(request.getResources()); } catch (Exception ignored) { }
                });
            }

            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                try {
                    Intent pick = p.createIntent();
                    pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, p.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
                    startActivityForResult(Intent.createChooser(pick, "Choose file"), FILE_CHOOSER);
                } catch (Exception e) {
                    fileCb = null;
                    return false;
                }
                return true;
            }
        });

        web.setDownloadListener((url, userAgent, contentDisposition, mimeType, len) -> {
            if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) return;
            try {
                DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
                String name = URLUtil.guessFileName(url, contentDisposition, mimeType);
                String ck = CookieManager.getInstance().getCookie(url);
                if (ck != null) r.addRequestHeader("Cookie", ck);
                r.addRequestHeader("User-Agent", userAgent);
                r.setMimeType(mimeType);
                r.setTitle(name);
                r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
                ((DownloadManager) getSystemService(DOWNLOAD_SERVICE)).enqueue(r);
                Toast.makeText(this, "Downloading " + name, Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                openOutside(url);
            }
        });

        // Phone back button / back swipe: the page decides (closes popups first, then goes back
        // inside the app). It never navigates to other portal pages.
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                web.evaluateJavascript(
                        "(function(){try{return window.LIFE_APP_BACK?String(window.LIFE_APP_BACK()):'none';}catch(e){return 'none';}})()",
                        res -> {
                            String r = res == null ? "none" : res.replace("\"", "");
                            if ("handled".equals(r)) return;
                            if ("exit".equals(r)) { moveTaskToBack(true); return; }
                            // page has no handler (e.g. login screen)
                            String cur = web.getUrl();
                            if (cur != null && !isAppPage(cur) && web.canGoBack()) { web.goBack(); return; }
                            if (cur != null && !isAppPage(cur) && !cur.contains("/login")) { web.loadUrl(startUrl); return; }
                            moveTaskToBack(true);
                        });
            }
        });

        createChannel();
        askPermissionsOnce();

        if (savedInstanceState != null) web.restoreState(savedInstanceState);
        else web.loadUrl(startUrl);

        if (lockAvailable()) { showLock(true); askUnlock(); } else { unlocked = true; }
    }

    private boolean isAppPage(String url) {
        try {
            Uri u = Uri.parse(url);
            Uri s = Uri.parse(startUrl);
            return host.equals(u.getHost()) && s.getPath() != null && s.getPath().equals(u.getPath());
        } catch (Exception e) { return false; }
    }

    private boolean handleUrl(String url) {
        if (url == null) return false;
        Uri u = Uri.parse(url);
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
        if (scheme.equals("http") || scheme.equals("https")) {
            if (host.equals(u.getHost())) return false; // stay inside the app
            openOutside(url);
            return true;
        }
        if (scheme.equals("tel")) {
            startActivitySafe(new Intent(Intent.ACTION_DIAL, u));
            return true;
        }
        if (scheme.equals("intent")) {
            try {
                Intent i = Intent.parseUri(url, Intent.URI_INTENT_SCHEME);
                startActivity(i);
            } catch (Exception e) {
                try {
                    Intent i = Intent.parseUri(url, Intent.URI_INTENT_SCHEME);
                    String fb = i.getStringExtra("browser_fallback_url");
                    if (fb != null) openOutside(fb);
                } catch (Exception ignored) { }
            }
            return true;
        }
        // whatsapp:, mailto:, sms:, upi:, market: ...
        openOutside(url);
        return true;
    }

    private void openOutside(String url) {
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivitySafe(i);
    }

    private void startActivitySafe(Intent i) {
        try { startActivity(i); }
        catch (ActivityNotFoundException e) { Toast.makeText(this, "No app found to open this", Toast.LENGTH_SHORT).show(); }
        catch (Exception e) { Toast.makeText(this, "Could not open", Toast.LENGTH_SHORT).show(); }
    }

    /* ---------------- screen lock (fingerprint / PIN / pattern) ---------------- */

    private boolean lockAvailable() {
        try {
            int a = BiometricManager.from(this).canAuthenticate(
                    BiometricManager.Authenticators.BIOMETRIC_WEAK | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
            return a == BiometricManager.BIOMETRIC_SUCCESS;
        } catch (Exception e) { return false; }
    }

    private void showLock(boolean on) { lockView.setVisibility(on ? View.VISIBLE : View.GONE); }

    private void askUnlock() {
        if (!lockAvailable()) { unlocked = true; showLock(false); return; }
        Executor ex = ContextCompat.getMainExecutor(this);
        BiometricPrompt bp = new BiometricPrompt(this, ex, new BiometricPrompt.AuthenticationCallback() {
            @Override
            public void onAuthenticationSucceeded(@NonNull BiometricPrompt.AuthenticationResult result) {
                unlocked = true;
                showLock(false);
            }
        });
        BiometricPrompt.PromptInfo info = new BiometricPrompt.PromptInfo.Builder()
                .setTitle("Unlock LIFE ERP")
                .setSubtitle("Use your fingerprint, face, PIN or pattern")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK
                        | BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                .build();
        try { bp.authenticate(info); } catch (Exception e) { unlocked = true; showLock(false); }
    }

    /* ---------------- lifecycle ---------------- */

    @Override
    protected void onStart() {
        super.onStart();
        if (bgSince > 0 && SystemClock.elapsedRealtime() - bgSince > RELOCK_MS && lockAvailable()) {
            unlocked = false;
            showLock(true);
            askUnlock();
        }
        bgSince = 0;
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
        setBg(false);
        if (callId != null && callLeft) ui.postDelayed(this::finishCall, 1500);
    }

    @Override
    protected void onPause() {
        super.onPause();
        setBg(true);
        CookieManager.getInstance().flush();
        if (callId != null) callLeft = true;
    }

    @Override
    protected void onStop() {
        super.onStop();
        bgSince = SystemClock.elapsedRealtime();
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    private void setBg(boolean bg) {
        if (web != null) web.evaluateJavascript("window.LIFE_APP_BG=" + bg + ";", null);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == FILE_CHOOSER && fileCb != null) {
            Uri[] res = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    res = new Uri[n];
                    for (int i = 0; i < n; i++) res[i] = data.getClipData().getItemAt(i).getUri();
                } else if (data.getData() != null) {
                    res = new Uri[]{data.getData()};
                }
            }
            fileCb.onReceiveValue(res);
            fileCb = null;
        }
    }

    /* ---------------- permissions (asked once) ---------------- */

    private void askPermissionsOnce() {
        if (getPreferences(MODE_PRIVATE).getBoolean("asked13", false)) return;
        getPreferences(MODE_PRIVATE).edit().putBoolean("asked13", true).apply();
        List<String> need = new ArrayList<>();
        String[] all = {Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO, Manifest.permission.CALL_PHONE,
                Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_PHONE_STATE};
        for (String p : all) if (!granted(p)) need.add(p);
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS))
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!need.isEmpty()) ActivityCompat.requestPermissions(this, need.toArray(new String[0]), PERMS);
    }

    private boolean granted(String p) {
        return ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED;
    }

    /* ---------------- notifications ---------------- */

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "LIFE ERP alerts", NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("Approvals, leave requests and targets");
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    /* ---------------- calls ---------------- */

    private void finishCall() {
        if (callId == null) return;
        final String id = callId, tel = callTel;
        final long t = callStart;
        callId = null; callTel = null; callLeft = false;
        try {
            JSONObject j = new JSONObject();
            j.put("callId", id);
            j.put("number", tel);
            JSONObject hit = findCall(tel, t - 5000);
            if (hit != null) {
                j.put("status", hit.optString("status"));
                j.put("talk", hit.optLong("talk"));
                j.put("ring", hit.optLong("ring"));
                j.put("start", hit.optLong("start"));
                j.put("source", "Phone Call Log");
            } else {
                j.put("status", "Unknown");
                j.put("start", t);
                j.put("source", "App Timer");
            }
            String js = "window.LIFE_CALL_DONE&&window.LIFE_CALL_DONE(" + JSONObject.quote(j.toString()) + ");";
            web.evaluateJavascript(js, null);
        } catch (Exception ignored) { }
    }

    private static String last10(String n) {
        String d = n == null ? "" : n.replaceAll("\\D", "");
        return d.length() > 10 ? d.substring(d.length() - 10) : d;
    }

    private JSONArray readCallLog(long since) {
        JSONArray out = new JSONArray();
        if (!granted(Manifest.permission.READ_CALL_LOG)) return out;
        String[] cols = {CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.DURATION, CallLog.Calls.TYPE};
        try (Cursor c = getContentResolver().query(CallLog.Calls.CONTENT_URI, cols,
                CallLog.Calls.DATE + ">=?", new String[]{String.valueOf(since)}, CallLog.Calls.DATE + " DESC")) {
            if (c == null) return out;
            int count = 0;
            while (c.moveToNext() && count < 500) {
                count++;
                long dur = c.getLong(2);
                int type = c.getInt(3);
                String t;
                switch (type) {
                    case CallLog.Calls.INCOMING_TYPE: t = "Incoming"; break;
                    case CallLog.Calls.MISSED_TYPE: t = "Missed"; break;
                    case CallLog.Calls.REJECTED_TYPE: t = "Missed"; break;
                    default: t = "Outgoing";
                }
                JSONObject o = new JSONObject();
                o.put("number", c.getString(0));
                o.put("start", c.getLong(1));
                o.put("talk", dur);
                o.put("ring", 0);
                o.put("type", t);
                o.put("status", dur > 0 ? "Answered" : "Not Answered");
                out.put(o);
            }
        } catch (Exception ignored) { }
        return out;
    }

    private JSONObject findCall(String tel, long since) {
        String want = last10(tel);
        JSONArray arr = readCallLog(since);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && last10(o.optString("number")).equals(want)) return o;
        }
        return null;
    }

    /* ---------------- JavaScript bridge: window.LifeApp ---------------- */

    private class Bridge {

        @JavascriptInterface
        public String version() { return "1.3"; }

        @JavascriptInterface
        public boolean isApp() { return true; }

        @JavascriptInterface
        public void dial(String tel, String id) {
            ui.post(() -> {
                String n = tel == null ? "" : tel.replaceAll("[^0-9+]", "");
                if (n.isEmpty()) return;
                callId = id == null ? "" : id;
                callTel = n;
                callStart = System.currentTimeMillis();
                callLeft = false;
                Uri u = Uri.parse("tel:" + n);
                Intent i = granted(Manifest.permission.CALL_PHONE) ? new Intent(Intent.ACTION_CALL, u) : new Intent(Intent.ACTION_DIAL, u);
                startActivitySafe(i);
            });
        }

        @JavascriptInterface
        public String getCallLog(String sinceMs) {
            long since;
            try { since = Long.parseLong(sinceMs); } catch (Exception e) { since = System.currentTimeMillis() - 86_400_000L; }
            return readCallLog(since).toString();
        }

        @JavascriptInterface
        public boolean uploadRecording(String id, String number, String startMs, String endMs) {
            // Android does not allow third-party apps to record calls; timing comes from the call log.
            return false;
        }

        @JavascriptInterface
        public void openExternal(String url) {
            ui.post(() -> {
                if (url == null) return;
                Uri u = Uri.parse(url);
                if ("tel".equalsIgnoreCase(u.getScheme())) startActivitySafe(new Intent(Intent.ACTION_DIAL, u));
                else openOutside(url);
            });
        }

        @JavascriptInterface
        public boolean shareImage(String base64, String text) {
            try {
                byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                File dir = new File(getCacheDir(), "share");
                if (!dir.exists() && !dir.mkdirs()) return false;
                File f = new File(dir, "LIFE_Report_" + System.currentTimeMillis() + ".png");
                try (FileOutputStream os = new FileOutputStream(f)) { os.write(bytes); }
                Uri uri = FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".files", f);
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("image/png");
                i.putExtra(Intent.EXTRA_STREAM, uri);
                if (text != null && !text.isEmpty()) i.putExtra(Intent.EXTRA_TEXT, text);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                ui.post(() -> startActivitySafe(Intent.createChooser(i, "Share report")));
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public void showNotice(String title, String body) {
            ui.post(() -> {
                try {
                    if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) return;
                    Intent open = new Intent(MainActivity.this, MainActivity.class);
                    open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                    PendingIntent pi = PendingIntent.getActivity(MainActivity.this, 0, open,
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                    NotificationCompat.Builder b = new NotificationCompat.Builder(MainActivity.this, CHANNEL)
                            .setSmallIcon(R.mipmap.ic_launcher)
                            .setContentTitle(title == null || title.isEmpty() ? "LIFE" : title)
                            .setContentText(body == null ? "" : body)
                            .setStyle(new NotificationCompat.BigTextStyle().bigText(body == null ? "" : body))
                            .setPriority(NotificationCompat.PRIORITY_HIGH)
                            .setAutoCancel(true)
                            .setContentIntent(pi);
                    NotificationManagerCompat.from(MainActivity.this).notify(noticeId++, b.build());
                } catch (SecurityException ignored) { }
            });
        }

        @JavascriptInterface
        public void exitApp() { ui.post(() -> moveTaskToBack(true)); }

        @JavascriptInterface
        public void logout() {
            ui.post(() -> {
                CookieManager.getInstance().removeAllCookies(null);
                CookieManager.getInstance().flush();
            });
        }
    }
}
