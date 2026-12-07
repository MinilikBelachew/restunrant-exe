package com.restorch.pos;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity {

    private static final String PREFS_NAME = "restorch_pos_prefs";
    private static final String KEY_SERVER_BASE = "server_base_url";
    private static final String DEFAULT_HOST = "192.168.1.200:3000";
    private static final String HOTSPOT_HOST = "192.168.137.1:3000";
    private static final int FILE_CHOOSER_REQ = 1001;
    private static final int CAMERA_PERM_REQ = 1002;

    private WebView webView;
    private View setupOverlay;
    private TextView statusText;
    private EditText hostInput;
    private ProgressBar spinner;
    private Button connectBtn;
    private Button scanBtn;
    private Button hotspotBtn;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ExecutorService bgExecutor = Executors.newCachedThreadPool();
    private ValueCallback<Uri[]> filePathCallback;
    private PermissionRequest pendingWebPermission;
    private volatile boolean isScanning = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Keep Waiter / Kitchen / Bar / Cashier screens awake during shifts
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0F172A"));

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#0F172A"));
        configureWebView();

        setupOverlay = buildSetupOverlay();

        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));
        root.addView(setupOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        setContentView(root);

        String savedBase = getSavedServerBase();
        if (savedBase != null && !savedBase.isEmpty()) {
            hostInput.setText(stripProtocol(savedBase));
            connectOrDiscoverOnStartup(savedBase);
        } else {
            hostInput.setText(DEFAULT_HOST);
            startAutoDiscovery(true);
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void configureWebView() {
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setLoadsImagesAutomatically(true);
        s.setMediaPlaybackRequiresUserGesture(false); // Allow Kitchen/Bar order chimes automatically
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(webView, true);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                CookieManager.getInstance().flush();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request != null && request.isForMainFrame()) {
                    view.stopLoading();
                    showOverlay("Connection lost to POS server (" + stripProtocol(getSavedServerBase()) + "). Tap Auto-Find or reconnect.");
                }
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                if (request == null) return;
                boolean wantsCamera = false;
                for (String res : request.getResources()) {
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res)) {
                        wantsCamera = true;
                        break;
                    }
                }
                if (wantsCamera && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    pendingWebPermission = request;
                    requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_PERM_REQ);
                } else {
                    request.grant(request.getResources());
                }
            }

            @Override
            public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                try {
                    Intent intent = params.createIntent();
                    startActivityForResult(intent, FILE_CHOOSER_REQ);
                    return true;
                } catch (ActivityNotFoundException e) {
                    filePathCallback = null;
                    return false;
                }
            }
        });
    }

    private View buildSetupOverlay() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.parseColor("#0F172A"));

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setGravity(Gravity.CENTER);
        int pad = dp(24);
        outer.setPadding(pad, pad, pad, pad);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(24), dp(28), dp(24), dp(24));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#1E293B"));
        cardBg.setCornerRadius(dp(18));
        cardBg.setStroke(dp(1), Color.parseColor("#334155"));
        card.setBackground(cardBg);

        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        cardParams.width = Math.min(getResources().getDisplayMetrics().widthPixels - dp(36), dp(420));

        TextView badge = new TextView(this);
        badge.setText("RESTORCH OFFLINE LAN");
        badge.setTextColor(Color.parseColor("#FB923C"));
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(badge);

        TextView title = new TextView(this);
        title.setText("Connect to POS Server");
        title.setTextColor(Color.parseColor("#F8FAFC"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(0, dp(6), 0, dp(6));
        card.addView(title);

        TextView sub = new TextView(this);
        sub.setText("For Waiter, Kitchen, Bar, Butcher & Cashier devices on the same Wi-Fi.");
        sub.setTextColor(Color.parseColor("#94A3B8"));
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        card.addView(sub);

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.setPadding(0, dp(16), 0, dp(12));

        spinner = new ProgressBar(this);
        LinearLayout.LayoutParams spParams = new LinearLayout.LayoutParams(dp(20), dp(20));
        spParams.rightMargin = dp(10);
        spinner.setVisibility(View.GONE);
        statusRow.addView(spinner, spParams);

        statusText = new TextView(this);
        statusText.setText("Ready to connect.");
        statusText.setTextColor(Color.parseColor("#E2E8F0"));
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusRow.addView(statusText);
        card.addView(statusRow);

        TextView inputLabel = new TextView(this);
        inputLabel.setText("Main POS Computer IP & Port");
        inputLabel.setTextColor(Color.parseColor("#CBD5E1"));
        inputLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        inputLabel.setPadding(0, dp(4), 0, dp(6));
        card.addView(inputLabel);

        hostInput = new EditText(this);
        hostInput.setHint("e.g. 192.168.1.200:3000");
        hostInput.setHintTextColor(Color.parseColor("#64748B"));
        hostInput.setTextColor(Color.parseColor("#F8FAFC"));
        hostInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        hostInput.setSingleLine(true);
        hostInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        hostInput.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable inputBg = new GradientDrawable();
        inputBg.setColor(Color.parseColor("#0F172A"));
        inputBg.setCornerRadius(dp(10));
        inputBg.setStroke(dp(1), Color.parseColor("#475569"));
        hostInput.setBackground(inputBg);
        card.addView(hostInput);

        connectBtn = makeButton("Connect Now", "#EA580C", "#FFFFFF");
        LinearLayout.LayoutParams btnMargin = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        btnMargin.topMargin = dp(14);
        connectBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String raw = hostInput.getText().toString().trim();
                connectToManualHost(raw);
            }
        });
        card.addView(connectBtn, btnMargin);

        scanBtn = makeButton("Auto-Find POS PC on Wi-Fi", "#334155", "#F8FAFC");
        LinearLayout.LayoutParams scanMargin = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        scanMargin.topMargin = dp(10);
        scanBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startAutoDiscovery(false);
            }
        });
        card.addView(scanBtn, scanMargin);

        hotspotBtn = makeButton("Use PC Hotspot (192.168.137.1)", "#1E293B", "#94A3B8");
        GradientDrawable hsBg = (GradientDrawable) hotspotBtn.getBackground();
        hsBg.setStroke(dp(1), Color.parseColor("#334155"));
        LinearLayout.LayoutParams hsMargin = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        hsMargin.topMargin = dp(10);
        hotspotBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hostInput.setText(HOTSPOT_HOST);
                connectToManualHost(HOTSPOT_HOST);
            }
        });
        card.addView(hotspotBtn, hsMargin);

        outer.addView(card, cardParams);
        scroll.addView(outer);
        return scroll;
    }

    private Button makeButton(String label, String bgColor, String textColor) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(label);
        b.setTextColor(Color.parseColor(textColor));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(bgColor));
        bg.setCornerRadius(dp(10));
        b.setBackground(bg);
        return b;
    }

    private void connectOrDiscoverOnStartup(final String savedBase) {
        setBusy(true, "Connecting to " + stripProtocol(savedBase) + "...");
        bgExecutor.execute(new Runnable() {
            @Override
            public void run() {
                final boolean ok = isFrontendReachable(savedBase, 1800);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (ok) {
                            openPosUrl(savedBase);
                        } else {
                            // Saved IP unreachable (e.g. router assigned new IP or switched to Hotspot) -> auto-scan!
                            startAutoDiscovery(true);
                        }
                    }
                });
            }
        });
    }

    private void connectToManualHost(String rawInput) {
        final String base = normalizeBaseUrl(rawInput);
        if (base == null) {
            setBusy(false, "Please enter a valid IP (e.g. 192.168.1.200:3000).");
            return;
        }
        setBusy(true, "Checking " + stripProtocol(base) + "...");
        bgExecutor.execute(new Runnable() {
            @Override
            public void run() {
                final boolean ok = isFrontendReachable(base, 2800);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (ok) {
                            saveServerBase(base);
                            openPosUrl(base);
                        } else {
                            setBusy(false, "Could not reach " + stripProtocol(base) + ". Make sure Restorch is open on the PC and you are on the same Wi-Fi.");
                        }
                    }
                });
            }
        });
    }

    private void startAutoDiscovery(final boolean autoConnectIfFound) {
        if (isScanning) return;
        isScanning = true;
        setupOverlay.setVisibility(View.VISIBLE);
        setBusy(true, "Scanning Wi-Fi for Restorch POS computer...");

        bgExecutor.execute(new Runnable() {
            @Override
            public void run() {
                final String foundBase = scanLanForRestorch();
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        isScanning = false;
                        if (foundBase != null) {
                            hostInput.setText(stripProtocol(foundBase));
                            saveServerBase(foundBase);
                            if (autoConnectIfFound || setupOverlay.getVisibility() == View.VISIBLE) {
                                openPosUrl(foundBase);
                            } else {
                                setBusy(false, "Found POS server at " + stripProtocol(foundBase));
                            }
                        } else {
                            setBusy(false, "POS PC not found automatically. Enter the PC's IP (check Restorch tray 'Tablet URLs') or tap Auto-Find again.");
                        }
                    }
                });
            }
        });
    }

    private String scanLanForRestorch() {
        // 1. Fast check priority static/hotspot IPs first (<0.6s)
        String[] fastCandidates = new String[]{
                "192.168.1.200",
                "192.168.0.200",
                "192.168.8.200",
                "192.168.137.1"
        };
        for (String ip : fastCandidates) {
            String hit = probeRestorchIp(ip, 550);
            if (hit != null) return hit;
        }

        // 2. Gather local private IPv4 /24 prefixes from Wi-Fi & network interfaces
        Set<String> prefixes = getLocalPrivatePrefixes();
        if (prefixes.isEmpty()) {
            prefixes.add("192.168.1.");
            prefixes.add("192.168.0.");
        }

        List<String> allIps = new ArrayList<>();
        for (String prefix : prefixes) {
            for (int i = 1; i <= 254; i++) {
                allIps.add(prefix + i);
            }
        }

        final AtomicBoolean foundFlag = new AtomicBoolean(false);
        ExecutorService pool = Executors.newFixedThreadPool(32);
        CompletionService<String> ecs = new ExecutorCompletionService<>(pool);
        List<Future<String>> futures = new ArrayList<>(allIps.size());

        try {
            for (final String candidateIp : allIps) {
                futures.add(ecs.submit(new Callable<String>() {
                    @Override
                    public String call() {
                        if (foundFlag.get()) return null;
                        String res = probeRestorchIp(candidateIp, 650);
                        if (res != null) {
                            foundFlag.set(true);
                        }
                        return res;
                    }
                }));
            }

            for (int i = 0; i < futures.size(); i++) {
                try {
                    Future<String> done = ecs.take();
                    String result = done.get();
                    if (result != null) {
                        for (Future<String> f : futures) {
                            f.cancel(true);
                        }
                        return result;
                    }
                } catch (Exception ignored) {
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return null;
    }

    private String probeRestorchIp(String ip, int timeoutMs) {
        // Verify Restorch NestJS backend health endpoint first so we never mistake a router for POS
        if (httpOk("http://" + ip + ":3001/backend/v1/health", timeoutMs)) {
            if (httpOk("http://" + ip + ":3000", timeoutMs + 300)) {
                return "http://" + ip + ":3000";
            }
            if (httpOk("http://" + ip + ":3002", timeoutMs + 300)) {
                return "http://" + ip + ":3002";
            }
            return "http://" + ip + ":3000";
        }
        return null;
    }

    private boolean isFrontendReachable(String baseUrl, int timeoutMs) {
        return httpOk(baseUrl + "/en/sign-in", timeoutMs) || httpOk(baseUrl, timeoutMs);
    }

    private boolean httpOk(String urlStr, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            URL u = new URL(urlStr);
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestMethod("GET");
            int code = conn.getResponseCode();
            return code >= 200 && code < 400;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private Set<String> getLocalPrivatePrefixes() {
        Set<String> prefixes = new LinkedHashSet<>();
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo info = wm.getConnectionInfo();
                if (info != null) {
                    int ip = info.getIpAddress();
                    if (ip != 0) {
                        String prefix = String.format("%d.%d.%d.",
                                (ip & 0xff),
                                (ip >> 8 & 0xff),
                                (ip >> 16 & 0xff));
                        if (!prefix.startsWith("127.")) {
                            prefixes.add(prefix);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }

        try {
            List<NetworkInterface> interfaces = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface nif : interfaces) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                List<InetAddress> addrs = Collections.list(nif.getInetAddresses());
                for (InetAddress addr : addrs) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String host = addr.getHostAddress();
                        if (host != null && isPrivateIpv4(host)) {
                            int lastDot = host.lastIndexOf('.');
                            if (lastDot > 0) {
                                prefixes.add(host.substring(0, lastDot + 1));
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return prefixes;
    }

    private boolean isPrivateIpv4(String ip) {
        return ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.");
    }

    private void openPosUrl(String baseUrl) {
        setBusy(false, "Connected to " + stripProtocol(baseUrl));
        setupOverlay.setVisibility(View.GONE);
        String target = baseUrl.endsWith("/") ? baseUrl + "en/sign-in" : baseUrl + "/en/sign-in";
        webView.loadUrl(target);
    }

    private void showOverlay(String message) {
        setBusy(false, message);
        setupOverlay.setVisibility(View.VISIBLE);
    }

    private void setBusy(boolean busy, String msg) {
        spinner.setVisibility(busy ? View.VISIBLE : View.GONE);
        statusText.setText(msg);
        connectBtn.setEnabled(!busy);
        scanBtn.setEnabled(!busy);
        hotspotBtn.setEnabled(!busy);
    }

    private String normalizeBaseUrl(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        if (!s.startsWith("http://") && !s.startsWith("https://")) {
            s = "http://" + s;
        }
        try {
            Uri uri = Uri.parse(s);
            String scheme = uri.getScheme() != null ? uri.getScheme() : "http";
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return null;
            int port = uri.getPort();
            if (port <= 0) {
                port = "http".equalsIgnoreCase(scheme) ? 3000 : -1;
            }
            return port > 0 ? (scheme + "://" + host + ":" + port) : (scheme + "://" + host);
        } catch (Exception e) {
            return null;
        }
    }

    private String stripProtocol(String url) {
        if (url == null) return "";
        return url.replaceFirst("^https?://", "").replaceAll("/+$", "");
    }

    private String getSavedServerBase() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        return prefs.getString(KEY_SERVER_BASE, "");
    }

    private void saveServerBase(String baseUrl) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        prefs.edit().putString(KEY_SERVER_BASE, baseUrl).apply();
    }

    private int dp(int val) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                val,
                getResources().getDisplayMetrics()
        ));
    }

    @Override
    public void onBackPressed() {
        if (setupOverlay.getVisibility() == View.VISIBLE) {
            if (webView.getUrl() != null && !webView.getUrl().isEmpty()) {
                setupOverlay.setVisibility(View.GONE);
                return;
            }
            super.onBackPressed();
            return;
        }
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Restorch POS")
                .setItems(new CharSequence[]{
                        "Reload Screen",
                        "Change Server IP / Re-Scan Wi-Fi",
                        "Exit Restorch"
                }, (dialog, which) -> {
                    if (which == 0 && webView != null) {
                        webView.reload();
                    } else if (which == 1) {
                        showOverlay("Current server: " + stripProtocol(getSavedServerBase()));
                    } else if (which == 2) {
                        finish();
                    }
                })
                .show();
    }

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (bgExecutor != null) {
            bgExecutor.shutdownNow();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == FILE_CHOOSER_REQ) {
            if (filePathCallback != null) {
                Uri[] results = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == CAMERA_PERM_REQ && pendingWebPermission != null) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                pendingWebPermission.grant(pendingWebPermission.getResources());
            } else {
                pendingWebPermission.deny();
            }
            pendingWebPermission = null;
        }
    }
}
