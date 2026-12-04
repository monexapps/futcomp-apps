import StoreKit
import SwiftUI
import WebKit

/// Owns the web view that shows futcomp.site and handles everything a browser normally would:
/// outside links (Safari), downloads (share sheet), JavaScript alerts/prompts, offline and refresh.
@MainActor
final class WebController: NSObject, ObservableObject {
    static let home = URL(string: "https://\(Brand.site)/?source=ios")!

    /// Tells every page it is inside the iOS app (the site then hides its header, footer and explanatory text).
    /// The root element may not exist yet at document start, so wait for it.
    static let appMarker = """
    (function () {
      try { sessionStorage.setItem('fc-in-app', 'ios'); } catch (e) {}
      function mark() { var d = document.documentElement; if (!d) return false; d.classList.add('in-app', 'in-ios-app', 'in-native-app'); return true; }
      if (!mark()) { new MutationObserver(function (m, o) { if (mark()) o.disconnect(); }).observe(document, { childList: true }); }
    })();
    """

    /// The website's AdSense isn't allowed (or wanted) inside the app: the app shows AdMob instead.
    static let blockAdSense = #"""
    [
      {"trigger": {"url-filter": "^https?://pagead2\\.googlesyndication\\.com"}, "action": {"type": "block"}},
      {"trigger": {"url-filter": "^https?://tpc\\.googlesyndication\\.com"}, "action": {"type": "block"}},
      {"trigger": {"url-filter": "^https?://googleads\\.g\\.doubleclick\\.net"}, "action": {"type": "block"}},
      {"trigger": {"url-filter": "^https?://fundingchoicesmessages\\.google\\.com"}, "action": {"type": "block"}}
    ]
    """#

    @Published var isOffline = false
    @Published var path = "/"

    let webView: WKWebView
    private let refresh = UIRefreshControl()
    private var downloads: [ObjectIdentifier: URL] = [:]
    private var firstPage = true

    override init() {
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .default()                 // keeps saved squads, Evos and settings between launches
        config.applicationNameForUserAgent = "FutCompApp/1.0 (iOS)"
        config.allowsInlineMediaPlayback = true
        // Lets the site know it is inside the app (e.g. to hide "Get the app")
        let marker = WKUserScript(source: WebController.appMarker, injectionTime: .atDocumentStart, forMainFrameOnly: true)
        config.userContentController.addUserScript(marker)
        let review = ReviewHandler()
        config.userContentController.add(review, name: "futcompReview")   // window.webkit.messageHandlers.futcompReview
        // FutComp Plus + price alerts (static/plus.js): window.webkit.messageHandlers.futcompPlus
        config.userContentController.addScriptMessageHandler(PlusHandler(), contentWorld: .page, name: "futcompPlus")

        webView = WKWebView(frame: .zero, configuration: config)
        super.init()

        webView.navigationDelegate = self
        webView.uiDelegate = self
        webView.allowsBackForwardNavigationGestures = true
        webView.isOpaque = false
        webView.backgroundColor = Brand.uiBackground
        webView.scrollView.backgroundColor = Brand.uiBackground
        webView.scrollView.contentInsetAdjustmentBehavior = .automatic

        refresh.tintColor = .white
        refresh.addTarget(self, action: #selector(pullToRefresh), for: .valueChanged)
        webView.scrollView.refreshControl = refresh

        #if DEBUG
        if #available(iOS 16.4, *) { webView.isInspectable = true }   // Safari > Develop menu while testing
        #endif

        // a tapped price alert opens the card (also when it launched the app)
        NotificationCenter.default.addObserver(forName: AppDelegate.openPath, object: nil, queue: .main) { [weak self] note in
            guard let path = note.object as? String else { return }
            Task { @MainActor in
                AppDelegate.pendingPath = nil
                self?.open(path: path)
            }
        }

        // block AdSense first, then open the site
        WKContentRuleListStore.default().compileContentRuleList(forIdentifier: "futcomp-no-adsense",
                                                                encodedContentRuleList: Self.blockAdSense) { [weak self] list, _ in
            Task { @MainActor in
                guard let self else { return }
                if let list { self.webView.configuration.userContentController.add(list) }
                if let path = AppDelegate.pendingPath, let url = URL(string: "https://\(Brand.site)\(path)") {
                    AppDelegate.pendingPath = nil
                    self.webView.load(URLRequest(url: url))
                } else {
                    self.webView.load(URLRequest(url: Self.home))
                }
            }
        }
    }

    /// Open a section of the site, e.g. "/chemarize/".
    func open(path: String) {
        guard let url = URL(string: "https://\(Brand.site)\(path)") else { return }
        isOffline = false
        webView.load(URLRequest(url: url))
    }

    func retry() {
        isOffline = false
        if webView.url == nil { webView.load(URLRequest(url: Self.home)) } else { webView.reload() }
    }

    @objc private func pullToRefresh() { webView.reload() }

    fileprivate func isOurs(_ url: URL) -> Bool {
        guard let host = url.host?.lowercased() else { return true }      // about:, data:, blob:
        return host == Brand.site || host == "www." + Brand.site
    }

    fileprivate func failed(_ error: Error) {
        refresh.endRefreshing()
        let e = error as NSError
        if e.domain == NSURLErrorDomain && e.code == NSURLErrorCancelled { return }
        if e.domain == "WebKitErrorDomain" && (e.code == 102 || e.code == 204) { return }   // interrupted by a download / outside link
        if e.domain == NSURLErrorDomain { isOffline = true }
    }

    // MARK: presenting native UI

    fileprivate func topViewController() -> UIViewController? {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let scene = scenes.first { $0.activationState == .foregroundActive } ?? scenes.first
        var vc = scene?.windows.first { $0.isKeyWindow }?.rootViewController ?? scene?.windows.first?.rootViewController
        while let presented = vc?.presentedViewController { vc = presented }
        return vc
    }

    fileprivate func share(_ items: [Any]) {
        guard let vc = topViewController() else { return }
        let sheet = UIActivityViewController(activityItems: items, applicationActivities: nil)
        if let pop = sheet.popoverPresentationController {         // iPad
            pop.sourceView = webView
            pop.sourceRect = CGRect(x: webView.bounds.midX, y: webView.bounds.maxY - 80, width: 1, height: 1)
        }
        vc.present(sheet, animated: true)
    }
}

// MARK: - Navigation

extension WebController: WKNavigationDelegate {
    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction) async -> WKNavigationActionPolicy {
        if action.shouldPerformDownload { return .download }
        guard let url = action.request.url else { return .allow }
        let scheme = url.scheme?.lowercased() ?? ""
        if ["data", "blob", "about"].contains(scheme) { return .allow }
        if ["mailto", "tel", "sms"].contains(scheme) {
            await UIApplication.shared.open(url)
            return .cancel
        }
        if isOurs(url) { return .allow }
        // Other sites (X, Chrome Web Store, EA...) open in Safari when you tap them; embedded content stays.
        let mainFrame = action.targetFrame?.isMainFrame ?? true
        if mainFrame && (action.navigationType == .linkActivated || action.targetFrame == nil) {
            await UIApplication.shared.open(url)
            return .cancel
        }
        return .allow
    }

    func webView(_ webView: WKWebView, decidePolicyFor response: WKNavigationResponse) async -> WKNavigationResponsePolicy {
        response.canShowMIMEType ? .allow : .download
    }

    func webView(_ webView: WKWebView, navigationAction: WKNavigationAction, didBecome download: WKDownload) {
        download.delegate = self
    }

    func webView(_ webView: WKWebView, navigationResponse: WKNavigationResponse, didBecome download: WKDownload) {
        download.delegate = self
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        refresh.endRefreshing()
        isOffline = false
        path = webView.url?.path ?? "/"
    }

    func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        path = webView.url?.path ?? path
        // a new page (tab, link or back): every 10th may show an interstitial
        if firstPage { firstPage = false } else { AdManager.shared.pageChanged() }
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        failed(error)
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        failed(error)
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        webView.reload()
    }
}

// MARK: - New windows and JavaScript dialogs

extension WebController: WKUIDelegate {
    /// target="_blank" links: our pages open here, others in Safari.
    func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
                 for action: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        if let url = action.request.url {
            if isOurs(url) { webView.load(action.request) } else { UIApplication.shared.open(url) }
        }
        return nil
    }

    func webView(_ webView: WKWebView, runJavaScriptAlertPanelWithMessage message: String,
                 initiatedByFrame frame: WKFrameInfo) async {
        await withCheckedContinuation { (done: CheckedContinuation<Void, Never>) in
            guard let vc = topViewController() else { done.resume(); return }
            let alert = UIAlertController(title: nil, message: message, preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: "OK", style: .default) { _ in done.resume() })
            vc.present(alert, animated: true)
        }
    }

    func webView(_ webView: WKWebView, runJavaScriptConfirmPanelWithMessage message: String,
                 initiatedByFrame frame: WKFrameInfo) async -> Bool {
        await withCheckedContinuation { (done: CheckedContinuation<Bool, Never>) in
            guard let vc = topViewController() else { done.resume(returning: false); return }
            let alert = UIAlertController(title: nil, message: message, preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in done.resume(returning: false) })
            alert.addAction(UIAlertAction(title: "OK", style: .default) { _ in done.resume(returning: true) })
            vc.present(alert, animated: true)
        }
    }

    func webView(_ webView: WKWebView, runJavaScriptTextInputPanelWithPrompt prompt: String,
                 defaultText: String?, initiatedByFrame frame: WKFrameInfo) async -> String? {
        await withCheckedContinuation { (done: CheckedContinuation<String?, Never>) in
            guard let vc = topViewController() else { done.resume(returning: nil); return }
            let alert = UIAlertController(title: nil, message: prompt, preferredStyle: .alert)
            alert.addTextField { $0.text = defaultText }
            alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in done.resume(returning: nil) })
            alert.addAction(UIAlertAction(title: "OK", style: .default) { [weak alert] _ in
                done.resume(returning: alert?.textFields?.first?.text ?? "")
            })
            vc.present(alert, animated: true)
        }
    }
}

// MARK: - Downloads (e.g. the squad image) go to the share sheet

extension WebController: WKDownloadDelegate {
    func download(_ download: WKDownload, decideDestinationUsing response: URLResponse,
                  suggestedFilename: String) async -> URL? {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let file = folder.appendingPathComponent(suggestedFilename.isEmpty ? "futcomp-squad.png" : suggestedFilename)
        downloads[ObjectIdentifier(download)] = file
        return file
    }

    func downloadDidFinish(_ download: WKDownload) {
        guard let file = downloads.removeValue(forKey: ObjectIdentifier(download)) else { return }
        if let image = UIImage(contentsOfFile: file.path) { share([image]) } else { share([file]) }
    }

    func download(_ download: WKDownload, didFailWithError error: Error, resumeData: Data?) {
        downloads.removeValue(forKey: ObjectIdentifier(download))
    }
}

// MARK: - Rating prompt

/// The site posts to `futcompReview` after a good moment (3rd comparison, a full-chemistry squad).
/// We ask at most once every 120 days and never in the first 2 days; Apple shows it at most 3 times a year on top of that.
final class ReviewHandler: NSObject, WKScriptMessageHandler {
    private let lastKey = "review.last", firstKey = "review.firstLaunch"

    override init() {
        super.init()
        if UserDefaults.standard.object(forKey: firstKey) == nil { UserDefaults.standard.set(Date(), forKey: firstKey) }
    }

    func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage) {
        let d = UserDefaults.standard, now = Date()
        let first = d.object(forKey: firstKey) as? Date ?? now
        if now.timeIntervalSince(first) < 2 * 86_400 { return }
        if let last = d.object(forKey: lastKey) as? Date, now.timeIntervalSince(last) < 120 * 86_400 { return }
        Task { @MainActor in
            let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            guard let scene = scenes.first(where: { $0.activationState == .foregroundActive }) else { return }
            d.set(now, forKey: lastKey)
            AppStore.requestReview(in: scene)
        }
    }
}
