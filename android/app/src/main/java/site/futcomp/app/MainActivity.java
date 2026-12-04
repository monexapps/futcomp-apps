package site.futcomp.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Base64;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.activity.EdgeToEdge;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.SystemBarStyle;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import com.google.android.material.bottomnavigation.BottomNavigationView;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.play.core.review.ReviewInfo;
import com.google.android.play.core.review.ReviewManager;
import com.google.android.play.core.review.ReviewManagerFactory;
import com.google.firebase.messaging.FirebaseMessaging;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.Collections;
import java.util.Map;

/** futcomp.site in one WebView, with a native tab bar, a native More screen and AdMob ads. */
public class MainActivity extends AppCompatActivity {

    static final String SITE = "futcomp.site";
    static final String HOME = "https://" + SITE + "/?source=app";
    static final String DISCLAIMER = "FutComp is not endorsed by or affiliated with EA or its licensors. "
            + "EA SPORTS FC, FC 27 and Ultimate Team are trademarks of Electronic Arts Inc.";

    /** Tells every page it is inside the app (the site then hides its header, footer and web tab bar). */
    static final String APP_MARKER = "(function(){try{sessionStorage.setItem('fc-in-app','native')}catch(e){}"
            + "function m(){var d=document.documentElement;if(!d)return false;d.classList.add('in-app','in-native-app');return true}"
            + "if(!m()){new MutationObserver(function(a,o){if(m())o.disconnect()}).observe(document,{childList:true})}})();";

    /** The website's AdSense isn't allowed (or wanted) inside the app: the app shows AdMob instead. */
    static final String[] BLOCKED_HOSTS = {"pagead2.googlesyndication.com", "tpc.googlesyndication.com",
            "googleads.g.doubleclick.net", "fundingchoicesmessages.google.com"};

    private WebView web;
    private SwipeRefreshLayout refresh;
    private View offline, divider;
    private FrameLayout banner;
    private BottomNavigationView tabs;
    private boolean keyboardOpen, syncingTab, firstPage = true, webGone;

    // FutComp Plus + price alerts
    private ActivityResultLauncher<String> notificationPermission;
    private Runnable afterPermission;
    private final Plus.PlanListener planListener = plan -> { if (Plus.get().adFree()) hideAds(); };

    // circuit breaker: the same page starting this many times this quickly means something is looping
    static final int LOOP_STARTS = 5;
    static final long LOOP_WINDOW_MS = 10_000;
    private String loopUrl;
    private final long[] loopTimes = new long[LOOP_STARTS];
    private int loopCount;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // draw behind the system bars on every Android version, with light (white) bar icons
        EdgeToEdge.enable(this, SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT));
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        getWindow().setBackgroundDrawableResource(R.color.brand_dark);   // drop the launch logo once we're up

        View root = findViewById(R.id.root);
        web = findViewById(R.id.web);
        refresh = findViewById(R.id.refresh);
        offline = findViewById(R.id.offline);
        banner = findViewById(R.id.banner);
        tabs = findViewById(R.id.tabs);
        divider = ((android.view.ViewGroup) root).getChildAt(2);

        edgeToEdge(root);
        setUpWebView();
        setUpTabs();

        refresh.setColorSchemeResources(R.color.accent);
        refresh.setProgressBackgroundColorSchemeResource(R.color.card);
        refresh.setOnChildScrollUpCallback((parent, child) -> web.getScrollY() > 0);
        refresh.setOnRefreshListener(() -> web.reload());
        findViewById(R.id.retry).setOnClickListener(v -> retry());

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (!webGone && web.canGoBack()) web.goBack();
                else { setEnabled(false); getOnBackPressedDispatcher().onBackPressed(); }
            }
        });

        notificationPermission = registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
            getSharedPreferences("plus", MODE_PRIVATE).edit().putBoolean("asked_push", true).apply();
            Runnable r = afterPermission;
            afterPermission = null;
            if (r != null) r.run();
        });
        Plus.get().addListener(planListener);

        Uri link = getIntent().getData();
        String alertUrl = alertPath(getIntent());
        if (savedInstanceState != null) web.restoreState(savedInstanceState);
        else if (alertUrl != null) web.loadUrl("https://" + SITE + alertUrl);
        else web.loadUrl(link != null && isOurs(link) ? link.toString() : HOME);

        Ads ads = Ads.get();
        ads.gatherConsent(this);
        ads.showBanner(this, banner);
    }

    // ------------------------------------------------------------------ layout

    /** The app draws behind the system bars: pad for them, and hide the tab bar + banner while typing. */
    private void edgeToEdge(View root) {
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
            keyboardOpen = insets.isVisible(WindowInsetsCompat.Type.ime());
            v.setPadding(sys.left, sys.top, sys.right, keyboardOpen ? ime.bottom : 0);
            tabs.setPadding(0, 0, 0, sys.bottom);
            updateChrome();
            return WindowInsetsCompat.CONSUMED;
        });
    }

    /** Tab bar and banner: hidden while the keyboard is up; the banner only once an ad has loaded. */
    void updateChrome() {
        int bars = keyboardOpen ? View.GONE : View.VISIBLE;
        tabs.setVisibility(bars);
        divider.setVisibility(bars);
        banner.setVisibility(!keyboardOpen && Boolean.TRUE.equals(banner.getTag()) ? View.VISIBLE : View.GONE);
    }

    // ------------------------------------------------------------------ web view

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void setUpWebView() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);                     // saved squads, Evos, settings
        s.setUserAgentString(s.getUserAgentString() + " FutCompApp/" + BuildConfig.VERSION_NAME + " (Android)");
        s.setSupportMultipleWindows(false);               // target=_blank opens here (outside sites go to the browser)
        s.setMediaPlaybackRequiresUserGesture(true);
        CookieManager.getInstance().setAcceptCookie(true);
        web.setBackgroundColor(getColor(R.color.brand_dark));
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true);   // chrome://inspect while testing

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(web, APP_MARKER, Collections.singleton("https://" + SITE));
        }
        web.addJavascriptInterface(new Bridge(), "FutCompAndroid");

        web.setWebChromeClient(new WebChromeClient());    // JavaScript alert / confirm / prompt dialogs
        web.setDownloadListener((url, ua, disposition, mime, length) -> {
            if (url.startsWith("data:")) shareDataUrl(url, "futcomp-squad.png", null);   // the squad image's Download button
            else openOutside(Uri.parse(url));
        });
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                String scheme = u.getScheme() == null ? "" : u.getScheme();
                if (scheme.equals("data") || scheme.equals("blob") || scheme.equals("about")) return false;
                if (isOurs(u) || !req.isForMainFrame()) return false;
                openOutside(u);                            // X, Chrome Web Store, EA, mailto: ...
                return true;
            }

            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                String host = req.getUrl().getHost();
                if (host != null) for (String h : BLOCKED_HOSTS) {
                    if (host.equals(h)) return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
                }
                return null;
            }

            @Override public void onPageStarted(WebView view, String url, Bitmap favicon) {
                if (looping(url)) {                           // never hammer the site: stop and let the person retry
                    view.stopLoading();
                    refresh.setRefreshing(false);
                    offline.setVisibility(View.VISIBLE);
                    return;
                }
                offline.setVisibility(View.GONE);
                if (firstPage) firstPage = false;
                else Ads.get().pageChanged(MainActivity.this);
            }

            @Override public void onPageFinished(WebView view, String url) {
                refresh.setRefreshing(false);
                syncTab(url);
                CookieManager.getInstance().flush();
            }

            @Override public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                syncTab(url);
            }

            @Override public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError error) {
                if (req.isForMainFrame()) { refresh.setRefreshing(false); offline.setVisibility(View.VISIBLE); }
            }

            @Override public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                // the page's renderer crashed or was killed: drop this WebView and wait for "Try again"
                // (restarting automatically can loop if it keeps crashing)
                if (view.getParent() instanceof android.view.ViewGroup) ((android.view.ViewGroup) view.getParent()).removeView(view);
                view.destroy();
                webGone = true;
                refresh.setRefreshing(false);
                offline.setVisibility(View.VISIBLE);
                return true;
            }
        });
    }

    /** True when {@code url} has started {@link #LOOP_STARTS} times within {@link #LOOP_WINDOW_MS}. */
    private boolean looping(String url) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (url == null || !url.equals(loopUrl)) { loopUrl = url; loopCount = 0; }
        loopTimes[loopCount % LOOP_STARTS] = now;
        loopCount++;
        if (loopCount < LOOP_STARTS) return false;
        long oldest = loopTimes[loopCount % LOOP_STARTS];       // the start LOOP_STARTS-1 loads ago
        return now - oldest < LOOP_WINDOW_MS;
    }

    private static boolean isOurs(Uri u) {
        String host = u.getHost();
        String scheme = u.getScheme();
        return host != null && ("https".equals(scheme) || "http".equals(scheme))
                && (host.equalsIgnoreCase(SITE) || host.equalsIgnoreCase("www." + SITE));
    }

    private void openOutside(Uri u) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, u));
        } catch (ActivityNotFoundException ignored) { }
    }

    private void open(String path) {
        if (webGone) { recreate(); return; }
        offline.setVisibility(View.GONE);
        web.loadUrl("https://" + SITE + path);
    }

    private void retry() {
        if (webGone) { recreate(); return; }                 // renderer crashed: a fresh screen and WebView
        offline.setVisibility(View.GONE);
        loopUrl = null;                                       // a deliberate retry resets the loop guard
        if (web.getUrl() == null) web.loadUrl(HOME); else web.reload();
    }

    /** Called by the site's share box (window.FutCompAndroid) because WebViews have no Web Share. */
    final class Bridge {
        @JavascriptInterface
        public void shareImage(String dataUrl, String name, String text) {
            runOnUiThread(() -> shareDataUrl(dataUrl, name, text));
        }

        /** FutComp Plus + price alerts (static/plus.js): info, enablePush, buy, restore, manage. Answers via FutCompPlusReply. */
        @JavascriptInterface
        public void plus(String id, String method, String argsJson) {
            runOnUiThread(() -> {
                if (webGone || web.getUrl() == null || !isOurs(Uri.parse(web.getUrl()))) return;   // only futcomp.site may ask
                JSONObject args;
                try { args = new JSONObject(argsJson == null ? "{}" : argsJson); } catch (JSONException e) { args = new JSONObject(); }
                handlePlus(id, method == null ? "" : method, args);
            });
        }

        /** The site asks after a good moment (3rd comparison, a full-chemistry squad). Google decides whether to show it. */
        @JavascriptInterface
        public void requestReview() {
            runOnUiThread(MainActivity.this::maybeAskForReview);
        }
    }

    // ------------------------------------------------------------------ FutComp Plus + price alerts

    private void handlePlus(String id, String method, JSONObject args) {
        Plus plus = Plus.get();
        switch (method) {
            case "info":
                plusInfo(info -> reply(id, info));
                break;
            case "enablePush":
                enablePush(() -> plusInfo(info -> reply(id, info)));
                break;
            case "buy":
                plus.buy(this, args.optString("product"), (error, cancelled) -> plusInfo(info -> {
                    JSONObject r = new JSONObject();
                    try {
                        r.put("ok", error == null && !cancelled);
                        r.put("cancelled", cancelled);
                        if (error != null) r.put("error", error);
                        r.put("info", info);
                    } catch (JSONException ignored) { }
                    reply(id, r);
                }));
                break;
            case "restore":
                plus.refreshPurchases(() -> plusInfo(info -> reply(id, info)));
                break;
            case "manage":
                openOutside(Uri.parse("https://play.google.com/store/account/subscriptions?package=" + getPackageName()));
                reply(id, new JSONObject());
                break;
            default:
                reply(id, new JSONObject());
        }
    }

    interface InfoCallback { void got(JSONObject info); }

    /** {device, token, push, plan, os, seasonUntil, products: [{id, price}]} */
    private void plusInfo(InfoCallback cb) {
        Plus plus = Plus.get();
        JSONObject info = new JSONObject();
        try {
            info.put("device", plus.deviceId());
            info.put("plan", plus.plan());
            info.put("os", "android");
            info.put("push", pushState());
            if ("season".equals(plus.plan())) info.put("seasonUntil", Plus.SEASON_UNTIL);
            JSONArray products = new JSONArray();
            for (Map.Entry<String, String> e : plus.prices().entrySet()) {
                products.put(new JSONObject().put("id", e.getKey()).put("price", e.getValue()));
            }
            info.put("products", products);
        } catch (JSONException ignored) { }
        if (!"granted".equals(info.optString("push"))) { cb.got(info); return; }
        FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> {
            try { if (task.isSuccessful()) info.put("token", task.getResult()); } catch (JSONException ignored) { }
            cb.got(info);
        });
    }

    private String pushState() {
        if (NotificationManagerCompat.from(this).areNotificationsEnabled()
                && (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                        == PackageManager.PERMISSION_GRANTED)) return "granted";
        boolean asked = getSharedPreferences("plus", MODE_PRIVATE).getBoolean("asked_push", false);
        return Build.VERSION.SDK_INT >= 33 && !asked ? "unknown" : "denied";
    }

    /** Asks for notification permission once (Android 13+); after that, opens FutComp's notification settings. */
    private void enablePush(Runnable then) {
        String state = pushState();
        if ("granted".equals(state)) { then.run(); return; }
        if ("unknown".equals(state) || (Build.VERSION.SDK_INT >= 33 && shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))) {
            afterPermission = then;
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS);
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
        } catch (ActivityNotFoundException ignored) { }
        then.run();
    }

    private void reply(String id, JSONObject result) {
        if (webGone) return;
        web.evaluateJavascript("window.FutCompPlusReply&&window.FutCompPlusReply(" + JSONObject.quote(id) + ","
                + JSONObject.quote(result.toString()) + ")", null);
    }

    /** Plus bought: take the ads away straight away. */
    private void hideAds() {
        Ads.get().destroyBanner();
        banner.removeAllViews();
        banner.setTag(null);
        updateChrome();
    }

    /** A tapped price alert notification carries the card's page in "url" (e.g. /player/123/?source=alert). */
    private static String alertPath(Intent intent) {
        String url = intent == null ? null : intent.getStringExtra("url");
        return url != null && url.startsWith("/") && !url.startsWith("//") ? url : null;
    }

    /** At most once every 120 days, never in the first 2 days after install, and Google applies its own quota on top. */
    private void maybeAskForReview() {
        android.content.SharedPreferences prefs = getSharedPreferences("review", MODE_PRIVATE);
        long now = System.currentTimeMillis(), last = prefs.getLong("last", 0);
        long installed = 0;
        try { installed = getPackageManager().getPackageInfo(getPackageName(), 0).firstInstallTime; } catch (Exception ignored) { }
        if (now - installed < 2L * 864e5 || (last > 0 && now - last < 120L * 864e5)) return;
        if (isFinishing() || isDestroyed()) return;
        ReviewManager manager = ReviewManagerFactory.create(this);
        manager.requestReviewFlow().addOnCompleteListener(task -> {
            if (!task.isSuccessful() || isFinishing()) return;
            ReviewInfo info = task.getResult();
            prefs.edit().putLong("last", System.currentTimeMillis()).apply();
            manager.launchReviewFlow(this, info);
        });
    }

    private void shareDataUrl(String dataUrl, String name, String text) {
        try {
            int comma = dataUrl.indexOf(',');
            if (!dataUrl.startsWith("data:image/") || comma < 0) return;
            byte[] bytes = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT);
            File dir = new File(getCacheDir(), "shared");
            if (!dir.exists() && !dir.mkdirs()) return;
            String safe = (name == null ? "" : name).replaceAll("[^A-Za-z0-9._-]", "-");
            File file = new File(dir, safe.endsWith(".png") ? safe : "futcomp.png");
            try (FileOutputStream out = new FileOutputStream(file)) { out.write(bytes); }
            Uri uri = FileProvider.getUriForFile(this, "site.futcomp.app.fileprovider", file);
            Intent send = new Intent(Intent.ACTION_SEND).setType("image/png")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (text != null) send.putExtra(Intent.EXTRA_TEXT, text);
            startActivity(Intent.createChooser(send, safe.contains("-vs-") ? "Share comparison" : "Share your squad"));
        } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------------ tabs + More

    private void setUpTabs() {
        tabs.setOnItemSelectedListener(item -> {
            if (syncingTab) return true;
            int id = item.getItemId();
            if (id == R.id.tab_more) { showMore(); return false; }
            if (id == R.id.tab_players) open("/");
            else if (id == R.id.tab_squad) open("/chemarize/");
            else if (id == R.id.tab_squadarize) open("/squadarize/");
            else if (id == R.id.tab_gallery) open("/gallery/");
            return true;
        });
        tabs.setOnItemReselectedListener(item -> {            // tap the current tab again: back to its start page
            if (syncingTab) return;                           // highlighting the tab for a page isn't a tap
            if (item.getItemId() == R.id.tab_more) showMore();
            else if (item.getItemId() == R.id.tab_players) open("/");
            else if (item.getItemId() == R.id.tab_squad) open("/chemarize/");
            else if (item.getItemId() == R.id.tab_squadarize) open("/squadarize/");
            else if (item.getItemId() == R.id.tab_gallery) open("/gallery/");
        });
    }

    /** Highlight the tab for the page on screen (none for pages like How To). */
    private void syncTab(String url) {
        if (url == null) return;
        String path = Uri.parse(url).getPath();
        if (path == null) path = "/";
        int id = 0;
        if (path.equals("/") || path.startsWith("/player/")) id = R.id.tab_players;
        else if (path.startsWith("/chemarize")) id = R.id.tab_squad;
        else if (path.startsWith("/squadarize") || path.startsWith("/team-builder")) id = R.id.tab_squadarize;
        else if (path.startsWith("/gallery")) id = R.id.tab_gallery;
        Menu menu = tabs.getMenu();
        if (id != 0 && tabs.getSelectedItemId() == id && menu.findItem(id).isChecked()) return;   // already showing
        syncingTab = true;
        if (id != 0) {
            menu.setGroupCheckable(0, true, true);
            tabs.setSelectedItemId(id);
        } else {
            menu.setGroupCheckable(0, true, false);
            for (int i = 0; i < menu.size(); i++) menu.getItem(i).setChecked(false);
            menu.setGroupCheckable(0, true, true);
        }
        syncingTab = false;
    }

    private void showMore() {
        BottomSheetDialog sheet = new BottomSheetDialog(this);
        View v = getLayoutInflater().inflate(R.layout.more_sheet, null);
        row(v, R.id.more_alerts, sheet, () -> open("/alerts/"));
        row(v, R.id.more_plus, sheet, () -> open("/alerts/#plus"));
        if (Plus.get().adFree()) ((TextView) v.findViewById(R.id.more_plus)).setText("⭐ FutComp Plus (your plan)");
        row(v, R.id.more_guides, sheet, () -> open("/guides/"));
        row(v, R.id.more_howto, sheet, () -> open("/howto/"));
        row(v, R.id.more_faq, sheet, () -> open("/faq/"));
        row(v, R.id.more_contact, sheet, () -> open("/contact/"));
        row(v, R.id.more_x, sheet, () -> openOutside(Uri.parse("https://x.com/futcomp_")));
        row(v, R.id.more_privacy, sheet, () -> open("/privacy/"));
        row(v, R.id.more_terms, sheet, () -> open("/terms/"));
        Ads ads = Ads.get();
        if (ads.privacyOptionsRequired()) {
            View choices = v.findViewById(R.id.more_privacy_choices);
            choices.setVisibility(View.VISIBLE);
            row(v, R.id.more_privacy_choices, sheet, () -> ads.showPrivacyOptions(this));
        }
        ((TextView) v.findViewById(R.id.more_disclaimer)).setText(DISCLAIMER);
        ((TextView) v.findViewById(R.id.more_version)).setText("Version " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")");
        Ads.NativeHolder nativeAd = ads.showNative(this, v.findViewById(R.id.more_native_ad));
        sheet.setOnDismissListener(d -> nativeAd.destroy());
        sheet.setContentView(v);
        sheet.show();
    }

    private static void row(View sheetView, int id, BottomSheetDialog sheet, Runnable action) {
        sheetView.findViewById(id).setOnClickListener(x -> { sheet.dismiss(); action.run(); });
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onNewIntent(@NonNull Intent intent) {
        super.onNewIntent(intent);
        Uri link = intent.getData();
        String alertUrl = alertPath(intent);
        if (alertUrl != null && !webGone) web.loadUrl("https://" + SITE + alertUrl);
        else if (link != null && isOurs(link) && !webGone) web.loadUrl(link.toString());
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        if (!webGone) web.saveState(outState);
    }

    @Override
    protected void onResume() {
        super.onResume();
        Plus.get().refreshPurchases(null);                  // a subscription may have ended or renewed
        if (!webGone) web.onResume();
    }

    @Override
    protected void onPause() {
        if (!webGone) web.onPause();
        CookieManager.getInstance().flush();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        Plus.get().removeListener(planListener);
        Ads.get().destroyBanner();
        if (!webGone) web.destroy();
        super.onDestroy();
    }
}
