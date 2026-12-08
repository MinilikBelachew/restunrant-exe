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
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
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
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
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
    private static final int FILE_CHOOSER_REQ = 1001;
    private static final int CAMERA_PERM_REQ = 1002;
    private static final long HEARTBEAT_INTERVAL_MS = 8000L;
    private static final long DOUBLE_BACK_WINDOW_MS = 700L;
    private static final int PROBE_OK = 1;
    private static final int PROBE_NEXT_PORT = 0;
    private static final int PROBE_HOST_OFFLINE = -1;
    private static final int[] FRONTEND_PORTS = new int[]{
            3010, 3012, 3013, 3014, 3015, 3016, 3011, 3000, 3002, 3003
    };

    private WebView webView;
    private View overlayContainer;

    // Clean Loading State Views
    private LinearLayout loadingPanel;
    private TextView loadingTitle;
    private TextView loadingSubtitle;

    // Clean Not-Found / Manual Fallback Card Views
    private LinearLayout actionCard;
    private TextView cardTitle;
    private TextView cardMessage;
    private Button rescanBtn;
    private TextView manualToggleLink;
    private TextView detailsToggleLink;
    private TextView detailsBox;
    private LinearLayout manualBox;
    private EditText hostInput;
    private Button connectBtn;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExecutor = Executors.newCachedThreadPool();
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;

    private ValueCallback<Uri[]> filePathCallback;
    private PermissionRequest pendingWebPermission;

    private volatile boolean isScanning = false;
    private volatile boolean serverReachable = false;
    private volatile boolean isResumed = false;
    private volatile String activeServerBase = "";
    private volatile String lastDiagnostic = "Ready";
    private int consecutiveFailures = 0;
    private long lastBackPressMs = 0L;

    private final Runnable heartbeatTask = new Runnable() {
        @Override
        public void run() {
            if (!isResumed) return;
            if (overlayContainer.getVisibility() != View.VISIBLE && !isScanning && !activeServerBase.isEmpty()) {
                final String target = activeServerBase;
                bgExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        final boolean alive = isServerAlive(target, 2400);
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!isResumed || isScanning) return;
                                if (alive) {
                                    consecutiveFailures = 0;
                                    serverReachable = true;
                                } else {
                                    consecutiveFailures++;
                                    if (consecutiveFailures >= 3 && overlayContainer.getVisibility() != View.VISIBLE) {
                                        consecutiveFailures = 0;
                                        serverReachable = false;
                                        if (webView != null) {
                                            webView.stopLoading();
                                        }
                                        startAutoDiscovery("Reconnecting to Restorch...", "Wi-Fi or server port changed — locating POS computer...");
                                    }
                                }
                            }
                        });
                    }
                });
            }
            mainHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#090D16"));

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#090D16"));
        configureWebView();

        overlayContainer = buildOverlayUi();

        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));
        root.addView(overlayContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        setContentView(root);
        registerWifiWatcher();

        showLoadingState("Loading Restorch...", "Connecting to your restaurant server...");

        String savedBase = getSavedServerBase();
        if (!savedBase.isEmpty()) {
            activeServerBase = savedBase;
            connectOrDiscoverOnStartup(savedBase);
        } else {
            startAutoDiscovery("Loading Restorch...", "Finding your restaurant server on Wi-Fi...");
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void configureWebView() {
        WebView.setWebContentsDebuggingEnabled(true);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setLoadsImagesAutomatically(true);
        s.setMediaPlaybackRequiresUserGesture(false);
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
                if (url != null && url.startsWith("http") && serverReachable) {
                    overlayContainer.setVisibility(View.GONE);
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request != null && request.isForMainFrame()) {
                    final String failedUrl = request.getUrl() != null ? request.getUrl().toString() : activeServerBase;
                    final String errDesc = error != null && error.getDescription() != null
                            ? error.getDescription().toString()
                            : "WebView error";
                    lastDiagnostic = "WebView failed on " + failedUrl + " (" + errDesc + ")";
                    if (isScanning) return;
                    bgExecutor.execute(new Runnable() {
                        @Override
                        public void run() {
                            boolean stillAlive = !activeServerBase.isEmpty() && isFrontendReachable(activeServerBase, 2200);
                            mainHandler.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (stillAlive || isScanning) return;
                                    serverReachable = false;
                                    if (webView != null) {
                                        webView.stopLoading();
                                    }
                                    startAutoDiscovery("Reconnecting...", "Finding your restaurant server on Wi-Fi...");
                                }
                            });
                        }
                    });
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

    private View buildOverlayUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.parseColor("#090D16"));

        LinearLayout centerWrap = new LinearLayout(this);
        centerWrap.setOrientation(LinearLayout.VERTICAL);
        centerWrap.setGravity(Gravity.CENTER);
        centerWrap.setPadding(dp(24), dp(32), dp(24), dp(32));

        // 1. Minimal Branded Loading Panel (Shown on startup & while auto-scanning)
        loadingPanel = new LinearLayout(this);
        loadingPanel.setOrientation(LinearLayout.VERTICAL);
        loadingPanel.setGravity(Gravity.CENTER);
        loadingPanel.setPadding(dp(20), dp(20), dp(20), dp(20));

        ImageView logoImg = new ImageView(this);
        logoImg.setImageResource(R.mipmap.ic_launcher);
        GradientDrawable logoMask = new GradientDrawable();
        logoMask.setCornerRadius(dp(18));
        logoImg.setBackground(logoMask);
        logoImg.setClipToOutline(true);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(72), dp(72));
        logoLp.bottomMargin = dp(20);
        loadingPanel.addView(logoImg, logoLp);

        ProgressBar spinner = new ProgressBar(this);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(Color.parseColor("#F97316")));
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(dp(36), dp(36));
        spLp.bottomMargin = dp(18);
        loadingPanel.addView(spinner, spLp);

        loadingTitle = new TextView(this);
        loadingTitle.setText("Loading Restorch...");
        loadingTitle.setTextColor(Color.parseColor("#F8FAFC"));
        loadingTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        loadingTitle.setTypeface(Typeface.DEFAULT_BOLD);
        loadingTitle.setGravity(Gravity.CENTER);
        loadingPanel.addView(loadingTitle);

        loadingSubtitle = new TextView(this);
        loadingSubtitle.setText("Finding your restaurant server on Wi-Fi...");
        loadingSubtitle.setTextColor(Color.parseColor("#94A3B8"));
        loadingSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        loadingSubtitle.setGravity(Gravity.CENTER);
        loadingSubtitle.setPadding(dp(12), dp(8), dp(12), 0);
        loadingPanel.addView(loadingSubtitle);

        centerWrap.addView(loadingPanel);

        // 2. Clean Action Card (Only shown if no server was found or manual setup requested)
        actionCard = new LinearLayout(this);
        actionCard.setOrientation(LinearLayout.VERTICAL);
        actionCard.setGravity(Gravity.CENTER_HORIZONTAL);
        actionCard.setPadding(dp(24), dp(28), dp(24), dp(24));
        actionCard.setVisibility(View.GONE);

        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#111827"));
        cardBg.setCornerRadius(dp(22));
        cardBg.setStroke(dp(1), Color.parseColor("#1F2937"));
        actionCard.setBackground(cardBg);

        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        cardLp.width = Math.min(getResources().getDisplayMetrics().widthPixels - dp(40), dp(400));

        ImageView cardLogo = new ImageView(this);
        cardLogo.setImageResource(R.mipmap.ic_launcher);
        GradientDrawable cardLogoMask = new GradientDrawable();
        cardLogoMask.setCornerRadius(dp(14));
        cardLogo.setBackground(cardLogoMask);
        cardLogo.setClipToOutline(true);
        LinearLayout.LayoutParams cardLogoLp = new LinearLayout.LayoutParams(dp(56), dp(56));
        cardLogoLp.bottomMargin = dp(16);
        actionCard.addView(cardLogo, cardLogoLp);

        cardTitle = new TextView(this);
        cardTitle.setText("Restaurant Server Not Found");
        cardTitle.setTextColor(Color.parseColor("#F8FAFC"));
        cardTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        cardTitle.setTypeface(Typeface.DEFAULT_BOLD);
        cardTitle.setGravity(Gravity.CENTER);
        actionCard.addView(cardTitle);

        cardMessage = new TextView(this);
        cardMessage.setText("Make sure Restorch is open on the main computer and this device is connected to the same Wi-Fi.");
        cardMessage.setTextColor(Color.parseColor("#94A3B8"));
        cardMessage.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        cardMessage.setGravity(Gravity.CENTER);
        cardMessage.setPadding(dp(4), dp(8), dp(4), dp(22));
        actionCard.addView(cardMessage);

        rescanBtn = makeButton("Scan Wi-Fi Again", "#F97316", "#FFFFFF");
        rescanBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startAutoDiscovery("Searching Wi-Fi...", "Looking for Restorch on this network...");
            }
        });
        actionCard.addView(rescanBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        manualToggleLink = new TextView(this);
        manualToggleLink.setText("Enter server address manually");
        manualToggleLink.setTextColor(Color.parseColor("#64748B"));
        manualToggleLink.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        manualToggleLink.setGravity(Gravity.CENTER);
        manualToggleLink.setPadding(dp(8), dp(18), dp(8), dp(4));
        manualToggleLink.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean show = manualBox.getVisibility() != View.VISIBLE;
                manualBox.setVisibility(show ? View.VISIBLE : View.GONE);
            }
        });
        actionCard.addView(manualToggleLink);

        manualBox = new LinearLayout(this);
        manualBox.setOrientation(LinearLayout.VERTICAL);
        manualBox.setPadding(0, dp(12), 0, 0);
        manualBox.setVisibility(View.GONE);

        hostInput = new EditText(this);
        hostInput.setHint("Server address");
        hostInput.setHintTextColor(Color.parseColor("#475569"));
        hostInput.setTextColor(Color.parseColor("#F8FAFC"));
        hostInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        hostInput.setSingleLine(true);
        hostInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        hostInput.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable inputBg = new GradientDrawable();
        inputBg.setColor(Color.parseColor("#0B0F19"));
        inputBg.setCornerRadius(dp(12));
        inputBg.setStroke(dp(1), Color.parseColor("#334155"));
        hostInput.setBackground(inputBg);
        manualBox.addView(hostInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        connectBtn = makeButton("Connect", "#1E293B", "#F8FAFC");
        GradientDrawable connBg = (GradientDrawable) connectBtn.getBackground();
        connBg.setStroke(dp(1), Color.parseColor("#334155"));
        LinearLayout.LayoutParams connLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        connLp.topMargin = dp(10);
        connectBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                connectToManualHost(hostInput.getText().toString().trim());
            }
        });
        manualBox.addView(connectBtn, connLp);

        actionCard.addView(manualBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        detailsToggleLink = new TextView(this);
        detailsToggleLink.setText("Show connection details");
        detailsToggleLink.setTextColor(Color.parseColor("#64748B"));
        detailsToggleLink.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        detailsToggleLink.setGravity(Gravity.CENTER);
        detailsToggleLink.setPadding(dp(8), dp(14), dp(8), dp(4));
        detailsToggleLink.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean show = detailsBox.getVisibility() != View.VISIBLE;
                detailsBox.setVisibility(show ? View.VISIBLE : View.GONE);
                detailsToggleLink.setText(show ? "Hide connection details" : "Show connection details");
            }
        });
        actionCard.addView(detailsToggleLink);

        detailsBox = new TextView(this);
        detailsBox.setTextColor(Color.parseColor("#94A3B8"));
        detailsBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        detailsBox.setTypeface(Typeface.MONOSPACE);
        detailsBox.setPadding(dp(12), dp(10), dp(12), dp(10));
        detailsBox.setVisibility(View.GONE);
        GradientDrawable detailsBg = new GradientDrawable();
        detailsBg.setColor(Color.parseColor("#0B0F19"));
        detailsBg.setCornerRadius(dp(10));
        detailsBg.setStroke(dp(1), Color.parseColor("#1E293B"));
        detailsBox.setBackground(detailsBg);
        LinearLayout.LayoutParams detLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        detLp.topMargin = dp(8);
        actionCard.addView(detailsBox, detLp);

        centerWrap.addView(actionCard, cardLp);
        scroll.addView(centerWrap);
        return scroll;
    }

    private Button makeButton(String label, String bgColor, String textColor) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(label);
        b.setTextColor(Color.parseColor(textColor));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(dp(16), dp(13), dp(16), dp(13));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(bgColor));
        bg.setCornerRadius(dp(12));
        b.setBackground(bg);
        return b;
    }

    private void showLoadingState(String title, String subtitle) {
        overlayContainer.setVisibility(View.VISIBLE);
        loadingPanel.setVisibility(View.VISIBLE);
        actionCard.setVisibility(View.GONE);
        loadingTitle.setText(title);
        loadingSubtitle.setText(subtitle);
    }

    private void showNotFoundState(String title, String message, boolean expandManual) {
        overlayContainer.setVisibility(View.VISIBLE);
        loadingPanel.setVisibility(View.GONE);
        actionCard.setVisibility(View.VISIBLE);
        cardTitle.setText(title);
        cardMessage.setText(message);
        manualBox.setVisibility(expandManual ? View.VISIBLE : View.GONE);
        if (detailsBox != null) {
            Set<String> prefixes = getLocalPrivatePrefixes();
            String subnetText = prefixes.isEmpty() ? "unknown" : android.text.TextUtils.join(", ", prefixes);
            detailsBox.setText("Wi-Fi subnets: " + subnetText + "\nLast check: " + lastDiagnostic);
        }
    }

    private void registerWifiWatcher() {
        try {
            connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (connectivityManager == null) return;
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    verifyCurrentServerAfterNetworkChange();
                }

                @Override
                public void onLost(Network network) {
                    verifyCurrentServerAfterNetworkChange();
                }
            };
            connectivityManager.registerDefaultNetworkCallback(networkCallback);
        } catch (Exception ignored) {
        }
    }

    private void verifyCurrentServerAfterNetworkChange() {
        if (!isResumed || isScanning || activeServerBase.isEmpty()) return;
        final String current = activeServerBase;
        bgExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(700);
                } catch (InterruptedException ignored) {
                }
                final boolean alive = isServerAlive(current, 1500);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!isResumed || isScanning) return;
                        if (!alive) {
                            serverReachable = false;
                            if (webView != null) {
                                webView.stopLoading();
                            }
                            startAutoDiscovery("Network Changed", "Finding Restorch on the new Wi-Fi...");
                        }
                    }
                });
            }
        });
    }

    private void connectOrDiscoverOnStartup(final String savedBase) {
        showLoadingState("Loading Restorch...", "Connecting to your restaurant server...");
        bgExecutor.execute(new Runnable() {
            @Override
            public void run() {
                String resolved = isFrontendReachable(savedBase, 2200) ? savedBase : null;
                if (resolved == null) {
                    try {
                        String host = Uri.parse(savedBase).getHost();
                        if (host != null && !host.isEmpty()) {
                            resolved = probeRestorchIp(host, 1500);
                        }
                    } catch (Exception ignored) {
                    }
                }
                final String finalUrl = resolved;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (finalUrl != null) {
                            saveServerBase(finalUrl);
                            openPosUrl(finalUrl);
                        } else {
                            startAutoDiscovery("Loading Restorch...", "Finding your restaurant server on Wi-Fi...");
                        }
                    }
                });
            }
        });
    }

    private void connectToManualHost(String rawInput) {
        final boolean hasExplicitPort = rawInput.matches(".*:\\d+(/.*)?$");
        final String base = normalizeBaseUrl(rawInput);
        if (base == null) {
            showNotFoundState("Invalid Server Address", "Please enter the server address shown in the Restorch tray menu.", true);
            return;
        }
        showLoadingState("Connecting...", "Checking restaurant server...");
        bgExecutor.execute(new Runnable() {
            @Override
            public void run() {
                String resolved = isFrontendReachable(base, 2600) ? base : null;
                if (resolved == null && !hasExplicitPort) {
                    try {
                        String host = Uri.parse(base).getHost();
                        if (host != null && !host.isEmpty()) {
                            resolved = probeRestorchIp(host, 1800);
                        }
                    } catch (Exception ignored) {
                    }
                }
                final String finalUrl = resolved;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (finalUrl != null) {
                            saveServerBase(finalUrl);
                            openPosUrl(finalUrl);
                        } else {
                            showNotFoundState(
                                    "Could Not Connect",
                                    "Server did not respond. Verify Restorch is running on the main computer and both devices share the same Wi-Fi.",
                                    true
                            );
                        }
                    }
                });
            }
        });
    }

    private void startAutoDiscovery(String title, String subtitle) {
        if (isScanning) return;
        isScanning = true;
        showLoadingState(title, subtitle);

        bgExecutor.execute(new Runnable() {
            @Override
            public void run() {
                final String foundBase = scanLanForRestorch();
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        isScanning = false;
                        if (foundBase != null) {
                            saveServerBase(foundBase);
                            openPosUrl(foundBase);
                        } else {
                            showNotFoundState(
                                    "Restaurant Server Not Found",
                                    "Make sure Restorch is running on the main computer and this device is connected to the same Wi-Fi.",
                                    false
                            );
                        }
                    }
                });
            }
        });
    }

    private String scanLanForRestorch() {
        // 0. If we previously knew a server IP, probe all fallback ports on that host first
        String saved = getSavedServerBase();
        if (!saved.isEmpty()) {
            try {
                String savedHost = Uri.parse(saved).getHost();
                if (savedHost != null && !savedHost.isEmpty()) {
                    String hit = probeRestorchIp(savedHost, 1600);
                    if (hit != null) return hit;
                }
            } catch (Exception ignored) {
            }
        }

        // 1. Fast probe common static & Windows Hotspot addresses with generous Wi-Fi timeout
        String[] fastCandidates = new String[]{
                "192.168.1.200",
                "192.168.0.200",
                "192.168.8.200",
                "192.168.137.1"
        };
        for (String ip : fastCandidates) {
            String hit = probeRestorchIp(ip, 1500);
            if (hit != null) return hit;
        }

        // 2. Scan active private Wi-Fi /24 subnets in parallel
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
                        String res = probeRestorchIp(candidateIp, 900);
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
        for (int port : FRONTEND_PORTS) {
            String base = "http://" + ip + ":" + port;
            int status = probeUrlStatus(base + "/en/sign-in", timeoutMs);
            if (status == PROBE_OK) {
                return base;
            }
            if (status == PROBE_HOST_OFFLINE) {
                // IP itself did not respond on TCP at all; skip probing extra ports on an offline IP
                return null;
            }
        }
        return null;
    }

    private boolean isServerAlive(String baseUrl, int timeoutMs) {
        return isFrontendReachable(baseUrl, timeoutMs);
    }

    private boolean isFrontendReachable(String baseUrl, int timeoutMs) {
        String target = baseUrl.endsWith("/") ? baseUrl + "en/sign-in" : baseUrl + "/en/sign-in";
        return probeUrlStatus(target, timeoutMs) == PROBE_OK;
    }

    private int probeUrlStatus(String urlStr, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            URL u = new URL(urlStr);
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestMethod("GET");
            int code = conn.getResponseCode();
            if (code >= 200 && code < 400) {
                lastDiagnostic = "OK (" + code + ") " + urlStr;
                return PROBE_OK;
            }
            lastDiagnostic = "HTTP " + code + " on " + urlStr;
            return PROBE_NEXT_PORT;
        } catch (ConnectException e) {
            lastDiagnostic = "Port closed on " + urlStr;
            return PROBE_NEXT_PORT;
        } catch (SocketTimeoutException | NoRouteToHostException e) {
            lastDiagnostic = "Timeout (" + timeoutMs + "ms) on " + urlStr;
            return PROBE_HOST_OFFLINE;
        } catch (Exception e) {
            lastDiagnostic = (e.getClass().getSimpleName()) + " on " + urlStr;
            return PROBE_NEXT_PORT;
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
        activeServerBase = baseUrl;
        serverReachable = true;
        consecutiveFailures = 0;
        String target = baseUrl.endsWith("/") ? baseUrl + "en/sign-in" : baseUrl + "/en/sign-in";
        showLoadingState("Loading Restorch...", "Opening workspace...");
        webView.loadUrl(target);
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
                port = "http".equalsIgnoreCase(scheme) ? 3010 : -1;
            }
            return port > 0 ? (scheme + "://" + host + ":" + port) : (scheme + "://" + host);
        } catch (Exception e) {
            return null;
        }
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

    private void showServerMenu() {
        new AlertDialog.Builder(this)
                .setTitle("Restorch")
                .setItems(new CharSequence[]{
                        "Reload Screen",
                        "Find Restaurant Server on Wi-Fi",
                        "Enter Server Address Manually",
                        "Exit Restorch"
                }, (dialog, which) -> {
                    if (which == 0 && webView != null) {
                        webView.reload();
                    } else if (which == 1) {
                        if (webView != null) webView.stopLoading();
                        startAutoDiscovery("Searching Wi-Fi...", "Looking for Restorch on this network...");
                    } else if (which == 2) {
                        if (webView != null) webView.stopLoading();
                        hostInput.setText("");
                        showNotFoundState("Connect Manually", "Enter the server address from the Restorch desktop tray.", true);
                    } else if (which == 3) {
                        finish();
                    }
                })
                .show();
    }

    @Override
    public void onBackPressed() {
        if (overlayContainer.getVisibility() == View.VISIBLE) {
            if (!isScanning && serverReachable && webView.getUrl() != null && !webView.getUrl().isEmpty()) {
                overlayContainer.setVisibility(View.GONE);
                return;
            }
            super.onBackPressed();
            return;
        }

        long now = System.currentTimeMillis();
        // Double-tap Back from ANY screen opens the Server Menu immediately
        if (now - lastBackPressMs <= DOUBLE_BACK_WINDOW_MS) {
            lastBackPressMs = 0L;
            if (webView != null) webView.stopLoading();
            showServerMenu();
            return;
        }
        lastBackPressMs = now;

        // If server is currently unreachable, never freeze trying to goBack() on a dead IP
        if (!serverReachable) {
            if (webView != null) webView.stopLoading();
            showServerMenu();
            return;
        }

        if (webView != null && webView.canGoBack()) {
            webView.goBack();
            Toast.makeText(this, "Press Back twice for Server Menu", Toast.LENGTH_SHORT).show();
            return;
        }

        showServerMenu();
    }

    @Override
    protected void onResume() {
        super.onResume();
        isResumed = true;
        mainHandler.removeCallbacks(heartbeatTask);
        mainHandler.postDelayed(heartbeatTask, HEARTBEAT_INTERVAL_MS);
    }

    @Override
    protected void onPause() {
        isResumed = false;
        mainHandler.removeCallbacks(heartbeatTask);
        super.onPause();
        CookieManager.getInstance().flush();
    }

    @Override
    protected void onDestroy() {
        isResumed = false;
        mainHandler.removeCallbacks(heartbeatTask);
        try {
            if (connectivityManager != null && networkCallback != null) {
                connectivityManager.unregisterNetworkCallback(networkCallback);
            }
        } catch (Exception ignored) {
        }
        super.onDestroy();
        bgExecutor.shutdownNow();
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
