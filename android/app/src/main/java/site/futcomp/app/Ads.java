package site.futcomp.app;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.ProcessLifecycleOwner;

import com.google.android.gms.ads.AdError;
import com.google.android.gms.ads.AdListener;
import com.google.android.gms.ads.AdLoader;
import com.google.android.gms.ads.AdRequest;
import com.google.android.gms.ads.AdSize;
import com.google.android.gms.ads.AdView;
import com.google.android.gms.ads.FullScreenContentCallback;
import com.google.android.gms.ads.LoadAdError;
import com.google.android.gms.ads.MobileAds;
import com.google.android.gms.ads.appopen.AppOpenAd;
import com.google.android.gms.ads.interstitial.InterstitialAd;
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback;
import com.google.android.gms.ads.nativead.MediaView;
import com.google.android.gms.ads.nativead.NativeAd;
import com.google.android.gms.ads.nativead.NativeAdView;
import com.google.android.ump.ConsentInformation;
import com.google.android.ump.ConsentRequestParameters;
import com.google.android.ump.UserMessagingPlatform;

import java.util.ArrayList;
import java.util.List;

/**
 * Everything AdMob: consent (Google UMP, needed in the EEA / UK), the banner above the tab bar, the native ad
 * on the More screen, an interstitial at most every {@link #PAGES_PER_INTERSTITIAL} page changes, and app open ads.
 */
public final class Ads implements DefaultLifecycleObserver, Application.ActivityLifecycleCallbacks {

    // Ad unit IDs come from app/build.gradle: FutComp's real units in release builds, Google's test units in debug.
    static final String BANNER = BuildConfig.AD_BANNER;
    static final String INTERSTITIAL = BuildConfig.AD_INTERSTITIAL;
    static final String APP_OPEN = BuildConfig.AD_APP_OPEN;
    static final String NATIVE = BuildConfig.AD_NATIVE;

    static final int PAGES_PER_INTERSTITIAL = 10;        // page changes (tabs or links) between interstitials
    static final long MIN_GAP_MS = 60_000;                // never two full-screen ads within a minute
    static final long APP_OPEN_AWAY_MS = 30_000;          // app open ad only after being away this long
    static final long APP_OPEN_TTL_MS = 4 * 3_600_000L;   // Google: app open ads expire after 4 hours
    static final long COLD_START_WAIT_MS = 4_000;         // at launch, show the app open ad only if it loads this fast

    private static Ads instance;

    private final Application app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Runnable> whenReady = new ArrayList<>();
    private ConsentInformation consent;
    private boolean starting, ready;

    private InterstitialAd interstitial;
    private boolean loadingInterstitial;
    private int pages;

    private AppOpenAd appOpen;
    private long appOpenLoadedAt;
    private boolean loadingAppOpen;
    private final long launchedAt = SystemClock.elapsedRealtime();
    private long backgroundAt;

    private boolean showingFullScreen;
    private long lastFullScreenAt = -MIN_GAP_MS;
    @Nullable private Activity current;

    static void init(Application app) {
        if (instance == null) instance = new Ads(app);
    }

    static Ads get() {
        return instance;
    }

    private Ads(Application app) {
        this.app = app;
        app.registerActivityLifecycleCallbacks(this);
        ProcessLifecycleOwner.get().getLifecycle().addObserver(this);
    }

    // ------------------------------------------------------------------ consent + start

    /** Ask for consent where the law needs it (Google's form), then start the SDK. Call from the main activity. */
    void gatherConsent(Activity activity) {
        consent = UserMessagingPlatform.getConsentInformation(app);
        ConsentRequestParameters params = new ConsentRequestParameters.Builder().build();
        consent.requestConsentInfoUpdate(activity, params,
                () -> UserMessagingPlatform.loadAndShowConsentFormIfRequired(activity, error -> {
                    if (consent.canRequestAds()) start();
                }),
                error -> {
                    if (consent.canRequestAds()) start();
                });
        if (consent.canRequestAds()) start();   // consent from an earlier launch: no need to wait
    }

    boolean privacyOptionsRequired() {
        return consent != null && consent.getPrivacyOptionsRequirementStatus()
                == ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED;
    }

    void showPrivacyOptions(Activity activity) {
        UserMessagingPlatform.showPrivacyOptionsForm(activity, error -> { });
    }

    private void start() {
        if (starting) return;
        starting = true;
        new Thread(() -> MobileAds.initialize(app, status -> main.post(() -> {
            ready = true;
            for (Runnable r : whenReady) r.run();
            whenReady.clear();
            loadInterstitial();
            loadAppOpen();
        }))).start();
    }

    private void whenReady(Runnable r) {
        if (ready) r.run(); else whenReady.add(r);
    }

    private static AdRequest request() {
        return new AdRequest.Builder().build();
    }

    // ------------------------------------------------------------------ banner

    /** Anchored adaptive banner in {@code container} (shown once an ad loads). */
    @Nullable AdView banner;

    void showBanner(Activity activity, FrameLayout container) {
        if (Plus.get().adFree()) return;                       // FutComp Plus: no ads
        whenReady(() -> {
            if (activity.isFinishing() || banner != null || Plus.get().adFree()) return;
            AdView view = new AdView(activity);
            view.setAdUnitId(BANNER);
            DisplayMetrics dm = activity.getResources().getDisplayMetrics();
            view.setAdSize(AdSize.getLargeAnchoredAdaptiveBannerAdSize(activity, (int) (dm.widthPixels / dm.density)));
            view.setAdListener(new AdListener() {
                @Override public void onAdLoaded() {
                    container.setTag(Boolean.TRUE);                         // MainActivity hides it while typing
                    if (activity instanceof MainActivity) ((MainActivity) activity).updateChrome();
                }
            });
            container.removeAllViews();
            container.addView(view);
            banner = view;
            view.loadAd(request());
        });
    }

    void destroyBanner() {
        if (banner != null) { banner.destroy(); banner = null; }
    }

    // ------------------------------------------------------------------ native advanced (More screen)

    /** Loads a native ad into {@code container}; returns a handle to destroy it when the screen closes. */
    NativeHolder showNative(Activity activity, FrameLayout container) {
        NativeHolder holder = new NativeHolder();
        if (Plus.get().adFree()) return holder;
        whenReady(() -> new AdLoader.Builder(activity, NATIVE)
                .forNativeAd(ad -> {
                    if (holder.closed || activity.isFinishing()) { ad.destroy(); return; }
                    holder.ad = ad;
                    NativeAdView view = (NativeAdView) LayoutInflater.from(activity).inflate(R.layout.native_ad, container, false);
                    bind(view, ad);
                    container.removeAllViews();
                    container.addView(view);
                })
                .build()
                .loadAd(request()));
        return holder;
    }

    static final class NativeHolder {
        NativeAd ad;
        boolean closed;

        void destroy() {
            closed = true;
            if (ad != null) { ad.destroy(); ad = null; }
        }
    }

    private static void bind(NativeAdView view, NativeAd ad) {
        TextView headline = view.findViewById(R.id.ad_headline);
        TextView body = view.findViewById(R.id.ad_body);
        TextView advertiser = view.findViewById(R.id.ad_advertiser);
        ImageView icon = view.findViewById(R.id.ad_icon);
        Button cta = view.findViewById(R.id.ad_cta);
        MediaView media = view.findViewById(R.id.ad_media);

        headline.setText(ad.getHeadline());
        view.setHeadlineView(headline);
        setOrHide(body, ad.getBody());
        view.setBodyView(body);
        setOrHide(advertiser, ad.getAdvertiser());
        view.setAdvertiserView(advertiser);
        if (ad.getIcon() != null) { icon.setImageDrawable(ad.getIcon().getDrawable()); icon.setVisibility(View.VISIBLE); }
        else icon.setVisibility(View.GONE);
        view.setIconView(icon);
        if (ad.getCallToAction() != null) { cta.setText(ad.getCallToAction()); cta.setVisibility(View.VISIBLE); }
        else cta.setVisibility(View.GONE);
        view.setCallToActionView(cta);
        if (ad.getMediaContent() != null) media.setMediaContent(ad.getMediaContent());
        view.setMediaView(media);
        view.setNativeAd(ad);
    }

    private static void setOrHide(TextView v, @Nullable String text) {
        v.setText(text);
        v.setVisibility(text == null || text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    // ------------------------------------------------------------------ interstitial: every 10 page changes

    private void loadInterstitial() {
        if (Plus.get().adFree()) return;
        if (!ready || interstitial != null || loadingInterstitial) return;
        loadingInterstitial = true;
        InterstitialAd.load(app, INTERSTITIAL, request(), new InterstitialAdLoadCallback() {
            @Override public void onAdLoaded(@NonNull InterstitialAd ad) { interstitial = ad; loadingInterstitial = false; }
            @Override public void onAdFailedToLoad(@NonNull LoadAdError error) { loadingInterstitial = false; }
        });
    }

    /** A new page started loading (tab, link or back). Every 10th one shows an interstitial, if one is ready. */
    void pageChanged(Activity activity) {
        pages++;
        if (pages < PAGES_PER_INTERSTITIAL) return;
        if (interstitial == null) { loadInterstitial(); return; }   // stays due: shown on a later page once loaded
        if (!canShowFullScreen()) return;
        InterstitialAd ad = interstitial;
        interstitial = null;
        pages = 0;
        ad.setFullScreenContentCallback(fullScreenDone(this::loadInterstitial));
        showingFullScreen = true;
        ad.show(activity);
    }

    // ------------------------------------------------------------------ app open

    private void loadAppOpen() {
        if (Plus.get().adFree() || !ready || loadingAppOpen || (appOpen != null && !appOpenExpired())) return;
        loadingAppOpen = true;
        AppOpenAd.load(app, APP_OPEN, request(), new AppOpenAd.AppOpenAdLoadCallback() {
            @Override public void onAdLoaded(@NonNull AppOpenAd ad) {
                appOpen = ad;
                appOpenLoadedAt = SystemClock.elapsedRealtime();
                loadingAppOpen = false;
                // first launch: show it straight away only if it was quick (no ad popping up mid-use)
                if (appOpenLoadedAt - launchedAt < COLD_START_WAIT_MS && backgroundAt == 0) showAppOpen();
            }
            @Override public void onAdFailedToLoad(@NonNull LoadAdError error) { loadingAppOpen = false; }
        });
    }

    private boolean appOpenExpired() {
        return SystemClock.elapsedRealtime() - appOpenLoadedAt > APP_OPEN_TTL_MS;
    }

    private void showAppOpen() {
        if (appOpen == null || appOpenExpired()) { appOpen = null; loadAppOpen(); return; }
        if (current == null || !(current instanceof MainActivity) || !canShowFullScreen()) return;
        AppOpenAd ad = appOpen;
        appOpen = null;
        ad.setFullScreenContentCallback(fullScreenDone(this::loadAppOpen));
        showingFullScreen = true;
        ad.show(current);
    }

    @Override public void onStart(@NonNull LifecycleOwner owner) {         // app came to the foreground
        if (backgroundAt > 0 && SystemClock.elapsedRealtime() - backgroundAt >= APP_OPEN_AWAY_MS) showAppOpen();
    }

    @Override public void onStop(@NonNull LifecycleOwner owner) {          // app went to the background
        backgroundAt = SystemClock.elapsedRealtime();
    }

    // ------------------------------------------------------------------ shared

    private boolean canShowFullScreen() {
        return !Plus.get().adFree() && !showingFullScreen && SystemClock.elapsedRealtime() - lastFullScreenAt >= MIN_GAP_MS;
    }

    private FullScreenContentCallback fullScreenDone(Runnable reload) {
        return new FullScreenContentCallback() {
            @Override public void onAdDismissedFullScreenContent() { finished(); }
            @Override public void onAdFailedToShowFullScreenContent(@NonNull AdError error) { finished(); }

            private void finished() {
                showingFullScreen = false;
                lastFullScreenAt = SystemClock.elapsedRealtime();
                reload.run();
            }
        };
    }

    @Override public void onActivityStarted(@NonNull Activity a) { if (!showingFullScreen) current = a; }
    @Override public void onActivityResumed(@NonNull Activity a) { if (!showingFullScreen) current = a; }
    @Override public void onActivityDestroyed(@NonNull Activity a) { if (current == a) current = null; }
    @Override public void onActivityCreated(@NonNull Activity a, @Nullable Bundle b) { }
    @Override public void onActivityPaused(@NonNull Activity a) { }
    @Override public void onActivityStopped(@NonNull Activity a) { }
    @Override public void onActivitySaveInstanceState(@NonNull Activity a, @NonNull Bundle b) { }
}
