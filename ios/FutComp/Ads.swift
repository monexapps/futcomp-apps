import AppTrackingTransparency
import GoogleMobileAds
import SwiftUI
import UserMessagingPlatform

/// Everything AdMob: consent (Google UMP for the EEA / UK, then Apple's tracking prompt), the banner above the
/// tab bar, the native ad on the More screen, an interstitial at most every `pagesPerInterstitial` page changes,
/// and app open ads.
@MainActor
final class AdManager: NSObject, ObservableObject {
    static let shared = AdManager()

    // Ad units: FutComp's real units in Release (App Store / TestFlight), Google's test units when run from Xcode
    // (Debug), so testing never touches the real account (tapping your own live ads can get it suspended).
    #if DEBUG
    static let bannerUnit = "ca-app-pub-3940256099942544/2435281174"
    static let interstitialUnit = "ca-app-pub-3940256099942544/4411468910"
    static let appOpenUnit = "ca-app-pub-3940256099942544/5575463023"
    static let nativeUnit = "ca-app-pub-3940256099942544/3986624511"
    #else
    static let bannerUnit = "ca-app-pub-5082123376845319/3017384805"
    static let interstitialUnit = "ca-app-pub-5082123376845319/5724981187"
    static let appOpenUnit = "ca-app-pub-5082123376845319/4083054467"
    static let nativeUnit = "ca-app-pub-5082123376845319/1542193592"
    #endif

    static let pagesPerInterstitial = 10           // page changes (tabs or links) between interstitials
    static let minGap: TimeInterval = 60            // never two full-screen ads within a minute
    static let appOpenAway: TimeInterval = 30       // app open ad only after being away this long
    static let appOpenTTL: TimeInterval = 4 * 3600  // Google: app open ads expire after 4 hours
    static let coldStartWait: TimeInterval = 4      // at launch, show the app open ad only if it loads this fast

    /// True once the SDK has started (consent allows ads); the banner appears then.
    @Published private(set) var ready = false
    @Published private(set) var bannerHeight: CGFloat = 0

    private var gathering = false
    private var starting = false
    private var trackingPending: (() -> Void)?
    private var interstitial: InterstitialAd?
    private var loadingInterstitial = false
    private var pages = 0
    private var appOpen: AppOpenAd?
    private var appOpenLoadedAt = Date.distantPast
    private var loadingAppOpen = false
    private let launchedAt = Date()
    private var backgroundAt: Date?
    private var showingFullScreen = false
    private var lastFullScreenAt = Date.distantPast
    private var banner: BannerView?

    // MARK: consent + start

    /// Ask for consent where the law needs it, then Apple's tracking prompt, then start the SDK.
    /// Called when the app becomes active: iOS only shows the tracking prompt to an active app.
    func gatherConsent() {
        #if DEBUG
        // App Store screenshots: run from Xcode with the launch argument -screenshots for no ads and no prompts
        if ProcessInfo.processInfo.arguments.contains("-screenshots") { Self.log("-screenshots: no consent, tracking prompt or ads"); return }
        #endif
        guard !gathering else { return }
        gathering = true
        Self.log("checking consent")
        ConsentInformation.shared.requestConsentInfoUpdate(with: RequestParameters()) { [weak self] error in
            Task { @MainActor in
                if let error {
                    Self.log("consent check failed: \(error.localizedDescription)")
                    self?.afterConsent()                  // still ask Apple's tracking question
                } else {
                    self?.presentConsentFormIfRequired()
                }
            }
        }
        if ConsentInformation.shared.canRequestAds { afterConsent() }   // consent from an earlier launch
    }

    /// The window may not be up yet on a cold start (seen on iPad): wait for it rather than skipping consent.
    private func presentConsentFormIfRequired(tries: Int = 0) {
        guard let vc = Self.topViewController() else {
            if tries < 20 {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) { self.presentConsentFormIfRequired(tries: tries + 1) }
            } else {
                afterConsent()
            }
            return
        }
        ConsentForm.loadAndPresentIfRequired(from: vc) { [weak self] error in
            Task { @MainActor in
                if let error { Self.log("consent form: \(error.localizedDescription)") }
                self?.afterConsent()
            }
        }
    }

    var privacyOptionsRequired: Bool {
        ConsentInformation.shared.privacyOptionsRequirementStatus == .required
    }

    func showPrivacyOptions() {
        guard let vc = Self.topViewController() else { return }
        ConsentForm.presentPrivacyOptionsForm(from: vc) { _ in }
    }

    /// The consent step is over (whatever its result): Apple's tracking prompt always comes next, then ads if allowed.
    private func afterConsent() {
        guard !starting else { return }
        starting = true
        requestTracking {
            Self.log("tracking: \(ATTrackingManager.trackingAuthorizationStatus.rawValue) (0 not asked, 1 restricted, 2 denied, 3 allowed)")
            if ConsentInformation.shared.canRequestAds {
                self.startSDK()
            } else {
                Self.log("no ads yet: consent not given or not checked; trying again next time the app opens")
                self.starting = false
                self.gathering = false
            }
        }
    }

    /// Apple's tracking prompt, before any ad request (ads still show, non-personalised, if the person says no).
    /// iOS silently skips the prompt if the app isn't fully frontmost (during launch, or while the consent form
    /// is closing), and then reports "not determined": wait a moment, and ask again when that happens.
    private func requestTracking(tries: Int = 0, then done: @escaping () -> Void) {
        guard ATTrackingManager.trackingAuthorizationStatus == .notDetermined else { done(); return }
        guard UIApplication.shared.applicationState == .active else {
            trackingPending = { self.requestTracking(tries: tries, then: done) }   // asked again in appBecameActive
            return
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) {
            Self.log("asking for tracking permission (try \(tries + 1))")
            ATTrackingManager.requestTrackingAuthorization { status in
                Task { @MainActor in
                    if status == .notDetermined && tries < 3 {
                        DispatchQueue.main.asyncAfter(deadline: .now() + 1) { self.requestTracking(tries: tries + 1, then: done) }
                    } else {
                        done()
                    }
                }
            }
        }
    }

    private func startSDK() {
        Self.log("starting ads")
        MobileAds.shared.start(completionHandler: { [weak self] _ in
            Task { @MainActor in
                guard let self else { return }
                self.ready = true
                self.loadInterstitial()
                self.loadAppOpen()
            }
        })
    }

    // MARK: banner

    /// The anchored adaptive banner (one for the app, kept between tab changes).
    func bannerView(width: CGFloat) -> BannerView {
        // (BannerSlot isn't shown at all for FutComp Plus)
        if let banner { return banner }
        let view = BannerView(adSize: currentOrientationAnchoredAdaptiveBanner(width: width))
        view.adUnitID = Self.bannerUnit
        view.rootViewController = Self.topViewController()
        view.delegate = self
        view.load(Request())
        banner = view
        return view
    }

    // MARK: interstitial: every 10 page changes

    private func loadInterstitial() {
        guard !Plus.shared.adFree, ready, interstitial == nil, !loadingInterstitial else { return }
        loadingInterstitial = true
        InterstitialAd.load(with: Self.interstitialUnit, request: Request()) { [weak self] ad, _ in
            Task { @MainActor in
                self?.interstitial = ad
                self?.loadingInterstitial = false
            }
        }
    }

    /// A new page started (tab, link or back). Every 10th one shows an interstitial, if one is ready.
    func pageChanged() {
        pages += 1
        guard pages >= Self.pagesPerInterstitial else { return }
        guard let ad = interstitial else { loadInterstitial(); return }   // stays due until one has loaded
        guard canShowFullScreen, let vc = Self.topViewController() else { return }
        interstitial = nil
        pages = 0
        ad.fullScreenContentDelegate = self
        showingFullScreen = true
        ad.present(from: vc)
    }

    // MARK: app open

    private func loadAppOpen() {
        guard !Plus.shared.adFree, ready, !loadingAppOpen else { return }
        if appOpen != nil && !appOpenExpired { return }
        loadingAppOpen = true
        AppOpenAd.load(with: Self.appOpenUnit, request: Request()) { [weak self] ad, _ in
            Task { @MainActor in
                guard let self else { return }
                self.loadingAppOpen = false
                guard let ad else { return }
                self.appOpen = ad
                self.appOpenLoadedAt = Date()
                // first launch: show it straight away only if it was quick (no ad popping up mid-use)
                if self.backgroundAt == nil && Date().timeIntervalSince(self.launchedAt) < Self.coldStartWait {
                    self.showAppOpen()
                }
            }
        }
    }

    private var appOpenExpired: Bool { Date().timeIntervalSince(appOpenLoadedAt) > Self.appOpenTTL }

    private func showAppOpen() {
        guard let ad = appOpen, !appOpenExpired else { appOpen = nil; loadAppOpen(); return }
        guard canShowFullScreen, let vc = Self.topViewController() else { return }
        appOpen = nil
        ad.fullScreenContentDelegate = self
        showingFullScreen = true
        ad.present(from: vc)
    }

    /// From the app's scene phase.
    func appBecameActive() {
        gatherConsent()                                    // first activation only
        if let pending = trackingPending { trackingPending = nil; pending() }
        if let away = backgroundAt, Date().timeIntervalSince(away) >= Self.appOpenAway { showAppOpen() }
    }

    func appWentToBackground() {
        backgroundAt = Date()
    }

    // MARK: shared

    private var canShowFullScreen: Bool {
        !Plus.shared.adFree && !showingFullScreen && Date().timeIntervalSince(lastFullScreenAt) >= Self.minGap
    }

    private func fullScreenFinished(_ ad: FullScreenPresentingAd) {
        showingFullScreen = false
        lastFullScreenAt = Date()
        if ad is InterstitialAd { loadInterstitial() } else { loadAppOpen() }
    }

    static func log(_ message: String) { print("[FutComp ads] " + message) }

    static func topViewController() -> UIViewController? {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let scene = scenes.first { $0.activationState == .foregroundActive } ?? scenes.first
        var vc = scene?.windows.first { $0.isKeyWindow }?.rootViewController ?? scene?.windows.first?.rootViewController
        while let presented = vc?.presentedViewController { vc = presented }
        return vc
    }
}

extension AdManager: FullScreenContentDelegate {
    nonisolated func adDidDismissFullScreenContent(_ ad: FullScreenPresentingAd) {
        Task { @MainActor in self.fullScreenFinished(ad) }
    }

    nonisolated func ad(_ ad: FullScreenPresentingAd, didFailToPresentFullScreenContentWithError error: Error) {
        Task { @MainActor in self.fullScreenFinished(ad) }
    }
}

extension AdManager: BannerViewDelegate {
    nonisolated func bannerViewDidReceiveAd(_ bannerView: BannerView) {
        Task { @MainActor in self.bannerHeight = bannerView.adSize.size.height }
    }

    nonisolated func bannerView(_ bannerView: BannerView, didFailToReceiveAdWithError error: Error) {
        Task { @MainActor in self.bannerHeight = 0 }
    }
}

// MARK: - SwiftUI views

/// The banner above the tab bar (takes no space until an ad has loaded).
struct BannerSlot: View {
    @ObservedObject private var ads = AdManager.shared
    @ObservedObject private var plus = Plus.shared

    var body: some View {
        if ads.ready && !plus.adFree {
            GeometryReader { geo in
                BannerRepresentable(width: geo.size.width)
            }
            .frame(height: ads.bannerHeight)
            .background(Brand.bar)
            .clipped()
        }
    }
}

private struct BannerRepresentable: UIViewRepresentable {
    let width: CGFloat

    func makeUIView(context: Context) -> UIView {
        let holder = UIView()
        let banner = AdManager.shared.bannerView(width: width)
        banner.removeFromSuperview()
        banner.translatesAutoresizingMaskIntoConstraints = false
        holder.addSubview(banner)
        NSLayoutConstraint.activate([
            banner.centerXAnchor.constraint(equalTo: holder.centerXAnchor),
            banner.topAnchor.constraint(equalTo: holder.topAnchor),
        ])
        return holder
    }

    func updateUIView(_ uiView: UIView, context: Context) {}
}

/// AdMob native advanced ad, styled as a FutComp card (More screen).
struct NativeAdCard: View {
    @StateObject private var loader = NativeAdLoader()

    var body: some View {
        Group {
            if let ad = loader.ad {
                NativeAdRepresentable(ad: ad).frame(height: 300)
            }
        }
        .onAppear { loader.load() }
    }
}

@MainActor
private final class NativeAdLoader: NSObject, ObservableObject, NativeAdLoaderDelegate {
    @Published var ad: NativeAd?
    private var adLoader: AdLoader?

    func load() {
        guard !Plus.shared.adFree, AdManager.shared.ready, ad == nil, adLoader == nil else { return }
        let loader = AdLoader(adUnitID: AdManager.nativeUnit, rootViewController: AdManager.topViewController(),
                              adTypes: [.native], options: nil)
        loader.delegate = self
        loader.load(Request())
        adLoader = loader
    }

    nonisolated func adLoader(_ adLoader: AdLoader, didReceive nativeAd: NativeAd) {
        Task { @MainActor in self.ad = nativeAd }
    }

    nonisolated func adLoader(_ adLoader: AdLoader, didFailToReceiveAdWithError error: Error) {}
}

private struct NativeAdRepresentable: UIViewRepresentable {
    let ad: NativeAd

    func makeUIView(context: Context) -> NativeAdView {
        let view = NativeAdView()
        view.backgroundColor = Brand.uiBackground
        view.layer.cornerRadius = 10
        view.layer.borderWidth = 1
        view.layer.borderColor = UIColor(Brand.border).cgColor
        view.clipsToBounds = true

        let badge = UILabel()
        badge.text = " Ad "
        badge.font = .boldSystemFont(ofSize: 11)
        badge.backgroundColor = UIColor(red: 0.96, green: 0.62, blue: 0.04, alpha: 1)
        badge.textColor = .black
        badge.layer.cornerRadius = 3
        badge.clipsToBounds = true

        let icon = UIImageView()
        icon.contentMode = .scaleAspectFit
        let advertiser = label(size: 12, color: UIColor(Brand.muted))
        let headline = label(size: 15, color: .white, bold: true, lines: 2)
        let body = label(size: 13, color: UIColor(Brand.muted), lines: 2)
        let media = MediaView()
        let cta = UIButton(type: .system)
        cta.backgroundColor = UIColor(Brand.accent)
        cta.setTitleColor(.white, for: .normal)
        cta.titleLabel?.font = .boldSystemFont(ofSize: 15)
        cta.layer.cornerRadius = 8
        cta.isUserInteractionEnabled = false               // the SDK handles the tap

        let top = UIStackView(arrangedSubviews: [badge, advertiser])
        top.spacing = 6
        let titles = UIStackView(arrangedSubviews: [top, headline])
        titles.axis = .vertical
        titles.alignment = .leading
        titles.spacing = 2
        let header = UIStackView(arrangedSubviews: [icon, titles])
        header.spacing = 10
        header.alignment = .center
        let stack = UIStackView(arrangedSubviews: [header, body, media, cta])
        stack.axis = .vertical
        stack.spacing = 8
        stack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 12),
            stack.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -12),
            stack.topAnchor.constraint(equalTo: view.topAnchor, constant: 12),
            stack.bottomAnchor.constraint(lessThanOrEqualTo: view.bottomAnchor, constant: -12),
            icon.widthAnchor.constraint(equalToConstant: 40),
            icon.heightAnchor.constraint(equalToConstant: 40),
            media.heightAnchor.constraint(equalToConstant: 150),
            cta.heightAnchor.constraint(equalToConstant: 44),
        ])

        headline.text = ad.headline
        body.text = ad.body
        body.isHidden = ad.body == nil
        advertiser.text = ad.advertiser
        icon.image = ad.icon?.image
        icon.isHidden = ad.icon == nil
        cta.setTitle(ad.callToAction, for: .normal)
        cta.isHidden = ad.callToAction == nil
        media.mediaContent = ad.mediaContent

        view.headlineView = headline
        view.bodyView = body
        view.advertiserView = advertiser
        view.iconView = icon
        view.callToActionView = cta
        view.mediaView = media
        view.nativeAd = ad
        return view
    }

    func updateUIView(_ uiView: NativeAdView, context: Context) {}

    private func label(size: CGFloat, color: UIColor, bold: Bool = false, lines: Int = 1) -> UILabel {
        let l = UILabel()
        l.font = bold ? .boldSystemFont(ofSize: size) : .systemFont(ofSize: size)
        l.textColor = color
        l.numberOfLines = lines
        return l
    }
}
