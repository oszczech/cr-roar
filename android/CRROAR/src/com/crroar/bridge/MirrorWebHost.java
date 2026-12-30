package com.crroar.bridge;

import android.app.Application;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * Application-scoped WebView host for {@link MirrorSession}: enforces offline-only URL allowlisting,
 * binds the JS bridge, handles renderer-process crash backoff without bringing down the bridge process,
 * and attaches/detaches the WebView across {@link MirrorActivity} lifecycles.
 */
final class MirrorWebHost {
    private static final int MAX_RENDER_CRASHES = 3;
    private static final long RENDER_CRASH_WINDOW_MS = 60_000L;
    private static boolean dataDirConfigured;

    /**
     * Isolates Chromium's data directory for the {@code :mirror} process on Android 9+ (API 28+).
     * Must be called before any {@link WebView} instance is constructed in this process.
     */
    static synchronized void initProcess(Context ctx) {
        if (dataDirConfigured) return;
        dataDirConfigured = true;
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                String proc = Application.getProcessName();
                if (proc != null && proc.endsWith(":mirror")) {
                    WebView.setDataDirectorySuffix("mirror");
                }
            } catch (RuntimeException e) {
                BLog.log("mirror_webview_datadir_err", "err", String.valueOf(e));
            }
        }
    }

    interface Callbacks {
        MirrorJsBridge jsBridge();
        String uid();
        boolean isVisible();
        String pillJs();
        void pushDisplayPrefs();
        void onPageFinished(WebView view);
        void onWebViewUnavailable();
        void onRenderProcessGone(ViewGroup parent, int idx, ViewGroup.LayoutParams lp, boolean didCrash, boolean halted, long backoffMs);
    }

    /** Quotes a string for {@code evaluateJavascript}, escaping U+2028/U+2029 JS line terminators. */
    static String jsQuote(String s) {
        String q = JSONObject.quote(s == null ? "" : s);
        if (q.indexOf('\u2028') >= 0) q = q.replace("\u2028", "\\u2028");
        if (q.indexOf('\u2029') >= 0) q = q.replace("\u2029", "\\u2029");
        return q;
    }

    /** Escapes U+2028/U+2029 inside already-serialized JSON passed to {@code evaluateJavascript}. */
    static String jsJson(String json) {
        if (json == null) return "null";
        String out = json;
        if (out.indexOf('\u2028') >= 0) out = out.replace("\u2028", "\\u2028");
        if (out.indexOf('\u2029') >= 0) out = out.replace("\u2029", "\\u2029");
        return out;
    }

    /** Allowed URLs inside the offline Mirror WebView (Vanadium/Chromium WebView safe). */
    static boolean allowedWebUrl(String scheme, String host) {
        if ("data".equals(scheme) || "blob".equals(scheme) || "about".equals(scheme)) return true;
        return "https".equals(scheme) && "mirror.crroar.local".equals(host);
    }

    private final Context app;
    private final Handler h;
    private final Callbacks cb;
    private WebView web;
    private boolean pageReady, compactMode, immersiveMode;
    private volatile boolean halted;
    private int renderCrashCount;
    private long renderCrashWindowStart;
    private volatile long lastFailMs;
    private volatile Runnable recoveryTask;

    MirrorWebHost(Context app, Handler h, Callbacks cb) {
        this.app = app;
        this.h = h;
        this.cb = cb;
    }

    boolean hasWebView() { return web != null; }
    boolean isPageReady() { return pageReady; }
    boolean isHalted() { return halted; }
    boolean isRecoveryPending() { return recoveryTask != null; }
    long lastFailMs() { return lastFailMs; }
    WebView current() { return web; }

    void clearCrashState() {
        halted = false;
        renderCrashCount = 0;
        renderCrashWindowStart = 0;
    }

    /** Wait before the count-th restart of the page within a minute: 1, 2, 4, 6 s; the first one after a memory kill 0.5 s. */
    static long recoveryDelayMs(int count, boolean crash) {
        if (!crash && count <= 1) return 500L;
        return Math.min(6000L, 1000L * (1L << Math.min(Math.max(count, 1) - 1, 3)));
    }

    void cancelRecovery() {
        if (recoveryTask != null) {
            h.removeCallbacks(recoveryTask);
            recoveryTask = null;
        }
    }

    void scheduleRecovery(Runnable r, long delayMs) {
        cancelRecovery();
        recoveryTask = () -> {
            recoveryTask = null;
            r.run();
        };
        h.postDelayed(recoveryTask, delayMs);
    }

    /** The session's WebView, created on first use (main thread only); null while Android has none (disabled or updating). */
    WebView getOrCreate() {
        if (halted) return null;
        if (web == null) {
            initProcess(app);
            WebView created;
            try {
                created = new WebView(app);
            } catch (RuntimeException e) {     // Android WebView disabled or mid-update: fail cleanly without crashing :mirror
                lastFailMs = SystemClock.elapsedRealtime();
                BLog.log("mirror_webview_unavailable", "err", String.valueOf(e));
                cb.onWebViewUnavailable();
                return null;
            }
            lastFailMs = 0;
            web = created;
            WebSettings ws = web.getSettings();
            ws.setJavaScriptEnabled(true);
            ws.setMediaPlaybackRequiresUserGesture(false);
            ws.setDomStorageEnabled(false);
            ws.setAllowFileAccess(false);
            ws.setAllowContentAccess(false);
            ws.setCacheMode(WebSettings.LOAD_NO_CACHE);
            ws.setSafeBrowsingEnabled(false);
            WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG);   // chrome://inspect in debug builds only
            web.setBackgroundColor(Widgets.BG);
            web.addJavascriptInterface(cb.jsBridge(), "Android");
            web.setWebChromeClient(new WebChromeClient() {
                @Override
                public boolean onConsoleMessage(ConsoleMessage m) {
                    BLog.log("mirror_js_console", "msg", m.message(), "line", m.lineNumber());
                    return true;
                }
            });
            web.setWebViewClient(new WebViewClient() {
                @Override
                public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    return true;   // mirror.html is self-contained; never navigate away with JS bridge attached
                }

                @Override
                public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                    Uri u = request != null ? request.getUrl() : null;
                    if (u == null || !allowedWebUrl(u.getScheme(), u.getHost())) {
                        return new WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", null,
                                new ByteArrayInputStream(new byte[0]));
                    }
                    if ("mirror.crroar.local".equals(u.getHost())) {
                        return new WebResourceResponse("text/plain", "utf-8", 204, "No Content", null,
                                new ByteArrayInputStream(new byte[0]));
                    }
                    return null;
                }

                @Override
                public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                    if (web != view) {
                        ViewGroup staleParent = view.getParent() instanceof ViewGroup ? (ViewGroup) view.getParent() : null;
                        if (staleParent != null) staleParent.removeView(view);
                        try { view.destroy(); } catch (Exception ignored) { }
                        return true;
                    }
                    boolean crash = detail != null && detail.didCrash();
                    // Android ending it for memory counts too: starting it over and over takes that memory from the scan.
                    long now = SystemClock.elapsedRealtime();
                    if (renderCrashWindowStart == 0 || now - renderCrashWindowStart > RENDER_CRASH_WINDOW_MS) {
                        renderCrashWindowStart = now;
                        renderCrashCount = 0;
                    }
                    renderCrashCount++;
                    boolean overCap = renderCrashCount > MAX_RENDER_CRASHES;
                    if (overCap) halted = true;
                    long backoffMs = recoveryDelayMs(renderCrashCount, crash);
                    BLog.log("mirror_webview_gone", "did_crash", crash, "count", renderCrashCount);
                    ViewGroup parent = view.getParent() instanceof ViewGroup ? (ViewGroup) view.getParent() : null;
                    int idx = parent != null ? parent.indexOfChild(view) : -1;
                    ViewGroup.LayoutParams lp = view.getLayoutParams();
                    if (parent != null) parent.removeView(view);
                    try { view.destroy(); } catch (Exception ignored) { }
                    web = null;
                    pageReady = false;
                    cancelRecovery();
                    cb.onRenderProcessGone(parent, idx, lp, crash, overCap, backoffMs);
                    return true;   // keep :mirror recoverable without crashing the process
                }

                @Override
                public void onPageFinished(WebView v, String url) {
                    if (web != v) return;
                    pageReady = true;
                    v.evaluateJavascript("mirrorStart(" + jsQuote(cb.uid()) + ")", null);
                    v.evaluateJavascript("window.setCompact && setCompact(" + compactMode + ")", null);
                    v.evaluateJavascript("window.setImmersive && setImmersive(" + immersiveMode + ")", null);
                    v.evaluateJavascript("window.setPageVisible && setPageVisible(" + cb.isVisible() + ")", null);
                    cb.pushDisplayPrefs();
                    // the quality pill from the start, so it can be set before Creality Scan connects
                    v.evaluateJavascript(cb.pillJs(), null);
                    cb.onPageFinished(v);
                }
            });
            // https base URL: a secure context for RTCPeerConnection; the page makes no network requests
            web.loadDataWithBaseURL("https://mirror.crroar.local/", readAsset("mirror.html"), "text/html", "utf-8", null);
        }
        return web;
    }

    /** Destroys a wedged WebView renderer and mounts a fresh one; returns true if re-attached into its prior parent. */
    boolean recreate(boolean hasUi) {
        WebView old = web;
        ViewGroup parent = old != null && old.getParent() instanceof ViewGroup ? (ViewGroup) old.getParent() : null;
        int idx = parent != null ? parent.indexOfChild(old) : -1;
        ViewGroup.LayoutParams lp = old != null ? old.getLayoutParams() : null;
        if (parent != null) parent.removeView(old);
        if (old != null) {
            try { old.destroy(); } catch (Exception ignored) { }
        }
        web = null;
        pageReady = false;
        WebView fresh = getOrCreate();
        if (fresh != null && parent != null && hasUi) {
            insertIntoParent(parent, fresh, idx, lp);
            return true;
        }
        return false;
    }

    static void insertIntoParent(ViewGroup parent, View view, int idx, ViewGroup.LayoutParams lp) {
        if (idx >= 0 && idx <= parent.getChildCount()) {
            if (lp != null) parent.addView(view, idx, lp); else parent.addView(view, idx);
        } else if (lp != null) parent.addView(view, lp); else parent.addView(view);
    }

    static void insertPlaceholder(ViewGroup parent, int idx, ViewGroup.LayoutParams lp) {
        if (parent != null) insertIntoParent(parent, new View(parent.getContext()), idx, lp);
    }

    static void replayCandidates(MirrorSignal sig, WebView v) {
        for (String[] c : sig.snapshotCandidates()) {
            v.evaluateJavascript("onCandidate(" + jsQuote(c[0]) + "," + jsQuote(c[1])
                    + "," + c[2] + "," + sig.gen + ")", null);
        }
    }

    void setLayoutFlags(boolean compact, boolean immersive) {
        h.post(() -> {
            compactMode = compact;
            immersiveMode = immersive;
            if (web != null && pageReady) {
                web.evaluateJavascript("window.setCompact && setCompact(" + compact + ")", null);
                web.evaluateJavascript("window.setImmersive && setImmersive(" + immersive + ")", null);
            }
        });
    }

    /** Put the WebView into an Activity's layout (removing it from wherever it was). */
    void attach(ViewGroup parent, ViewGroup.LayoutParams lp) {
        WebView w = getOrCreate();
        detach();
        if (w != null) parent.addView(w, lp);
        else parent.addView(new View(parent.getContext()), lp);   // keeps the page's layout
    }

    void detach() {
        if (web != null && web.getParent() instanceof ViewGroup) ((ViewGroup) web.getParent()).removeView(web);
    }

    void eval(String code) {
        h.post(() -> {
            if (web != null) web.evaluateJavascript(code, null);
        });
    }

    void evalNow(String code) {
        if (web != null) web.evaluateJavascript(code, null);
    }

    void evalIfReadyNow(String code) {
        if (web != null && pageReady) web.evaluateJavascript(code, null);
    }

    private String readAsset(String name) {
        try (InputStream in = app.getAssets().open(name)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
            return o.toString("UTF-8");
        } catch (Exception e) {
            return "<html><body style='color:#fff;background:#000'>mirror.html missing: " + e + "</body></html>";
        }
    }
}
