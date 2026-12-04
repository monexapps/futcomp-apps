import FirebaseCore
import FirebaseMessaging
import StoreKit
import SwiftUI
import UserNotifications
import WebKit

/// FutComp Plus (StoreKit 2): weekly "no ads", "unlimited alerts", the bundle of both, and a
/// one-off season pass (both, until the end of the FC 27 season, a non-renewing subscription).
/// The plan is cached so ads stay off from the first second after launch.
@MainActor
final class Plus: ObservableObject {
    static let shared = Plus()

    static let adFreeID = "futcomp_adfree_weekly"
    static let alertsID = "futcomp_alerts_weekly"
    static let bundleID = "futcomp_plus_weekly"
    static let seasonID = "futcomp_season_fc27"
    static let allIDs = [bundleID, adFreeID, alertsID, seasonID]
    /// The season pass ends when FC 28 takes over.
    static let seasonEnd = ISO8601DateFormatter().date(from: "2027-10-01T00:00:00Z")!
    static let seasonUntil = "30 Sep 2027"

    /// free · adfree · alerts · bundle · season
    @Published private(set) var plan: String = UserDefaults.standard.string(forKey: "plus.plan") ?? "free"
    private(set) var products: [String: Product] = [:]
    private var updates: Task<Void, Never>?

    var adFree: Bool { ["adfree", "bundle", "season"].contains(plan) }

    /// A random id for price alerts (no account needed); kept for the life of the install.
    var deviceID: String {
        if let id = UserDefaults.standard.string(forKey: "plus.device") { return id }
        let id = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        UserDefaults.standard.set(id, forKey: "plus.device")
        return id
    }

    private init() {
        updates = Task { [weak self] in
            for await result in Transaction.updates {          // renewals, refunds, Ask to Buy, other devices
                if case .verified(let t) = result { await t.finish() }
                await self?.refresh()
            }
        }
        Task { await loadProducts(); await refresh() }
    }

    func loadProducts() async {
        guard let list = try? await Product.products(for: Self.allIDs) else { return }
        for p in list { products[p.id] = p }
    }

    /// Works out the plan from what this Apple ID owns right now.
    func refresh() async {
        var owned = Set<String>()
        for await result in Transaction.currentEntitlements {
            guard case .verified(let t) = result, t.revocationDate == nil else { continue }
            if let end = t.expirationDate, end < Date() { continue }
            owned.insert(t.productID)
        }
        let newPlan: String
        if owned.contains(Self.seasonID) && Date() < Self.seasonEnd { newPlan = "season" }
        else if owned.contains(Self.bundleID) || (owned.contains(Self.adFreeID) && owned.contains(Self.alertsID)) { newPlan = "bundle" }
        else if owned.contains(Self.adFreeID) { newPlan = "adfree" }
        else if owned.contains(Self.alertsID) { newPlan = "alerts" }
        else { newPlan = "free" }
        if newPlan != plan {
            plan = newPlan
            UserDefaults.standard.set(newPlan, forKey: "plus.plan")
        }
    }

    enum BuyResult { case done, cancelled, pending, failed(String) }

    func buy(_ id: String) async -> BuyResult {
        if products[id] == nil { await loadProducts() }
        guard let product = products[id] else { return .failed("not available") }
        do {
            switch try await product.purchase() {
            case .success(let result):
                guard case .verified(let t) = result else { return .failed("could not verify") }
                await t.finish()
                await refresh()
                return .done
            case .userCancelled: return .cancelled
            case .pending: return .pending
            @unknown default: return .failed("unknown")
            }
        } catch {
            return .failed(error.localizedDescription)
        }
    }

    func restore() async {
        try? await AppStore.sync()
        await refresh()
    }
}

// MARK: - Push (Firebase Cloud Messaging)

/// Firebase start-up, the push token, and taps on price alert notifications.
final class AppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate, MessagingDelegate {
    /// Set when a price alert is tapped; the web view opens it (e.g. "/player/123/?source=alert").
    static let openPath = Notification.Name("futcompOpenPath")
    static var pendingPath: String?

    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions options: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        FirebaseApp.configure()
        Messaging.messaging().delegate = self
        UNUserNotificationCenter.current().delegate = self
        UNUserNotificationCenter.current().getNotificationSettings { s in
            if s.authorizationStatus == .authorized || s.authorizationStatus == .provisional {
                DispatchQueue.main.async { application.registerForRemoteNotifications() }
            }
        }
        _ = Plus.shared
        return true
    }

    func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken token: Data) {
        Messaging.messaging().apnsToken = token
    }

    // the site sends a new token to futcomp.site the next time a page opens (static/plus.js)
    func messaging(_ messaging: Messaging, didReceiveRegistrationToken fcmToken: String?) {}

    /// While the app is open: still show the banner.
    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void) {
        completionHandler([.banner, .sound, .list])
    }

    /// Tapped: open the card's page.
    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                                withCompletionHandler completionHandler: @escaping () -> Void) {
        let path = response.notification.request.content.userInfo["url"] as? String
        DispatchQueue.main.async {
            if let path, path.hasPrefix("/"), !path.hasPrefix("//") {
                AppDelegate.pendingPath = path
                NotificationCenter.default.post(name: AppDelegate.openPath, object: path)
            }
            completionHandler()
        }
    }
}

// MARK: - Bridge for the site (static/plus.js)

/// window.webkit.messageHandlers.futcompPlus.postMessage({method, args}) -> Promise<JSON string>
/// Methods: info, enablePush, buy {product}, restore, manage
@MainActor
final class PlusHandler: NSObject, WKScriptMessageHandlerWithReply {

    func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage) async -> (Any?, String?) {
        let host = message.frameInfo.securityOrigin.host.lowercased()
        guard host == Brand.site || host == "www." + Brand.site,
              let body = message.body as? [String: Any], let method = body["method"] as? String else {
            return (nil, "not allowed")
        }
        let args = body["args"] as? [String: Any] ?? [:]
        do {
            let result: [String: Any]
            switch method {
            case "info":
                result = await info()
            case "enablePush":
                await enablePush()
                result = await info()
            case "buy":
                switch await Plus.shared.buy(args["product"] as? String ?? "") {
                case .done: result = ["ok": true, "info": await info()]
                case .cancelled: result = ["ok": false, "cancelled": true]
                case .pending: result = ["ok": false, "error": "waiting for approval"]
                case .failed(let e): result = ["ok": false, "error": e]
                }
            case "restore":
                await Plus.shared.restore()
                result = await info()
            case "manage":
                if let scene = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene })
                    .first(where: { $0.activationState == .foregroundActive }) {
                    try? await AppStore.showManageSubscriptions(in: scene)
                    await Plus.shared.refresh()
                }
                result = [:]
            default:
                result = [:]
            }
            let json = (try? JSONSerialization.data(withJSONObject: result)).flatMap { String(data: $0, encoding: .utf8) } ?? "{}"
            return (json, nil)
        }
    }

    /// {device, token, push, plan, os, seasonUntil, products: [{id, price}]}
    private func info() async -> [String: Any] {
        let plus = Plus.shared
        if plus.products.isEmpty { await plus.loadProducts() }
        let settings = await UNUserNotificationCenter.current().notificationSettings()
        let push: String
        switch settings.authorizationStatus {
        case .authorized, .provisional, .ephemeral: push = "granted"
        case .denied: push = "denied"
        default: push = "unknown"
        }
        var out: [String: Any] = [
            "device": plus.deviceID, "plan": plus.plan, "os": "ios", "push": push,
            "products": plus.products.values.map { ["id": $0.id, "price": $0.displayPrice] },
        ]
        if plus.plan == "season" { out["seasonUntil"] = Plus.seasonUntil }
        if push == "granted", Messaging.messaging().apnsToken != nil, let token = try? await Messaging.messaging().token() {
            out["token"] = token
        }
        return out
    }

    /// Asks once; after a "Don't allow", opens FutComp's page in Settings.
    private func enablePush() async {
        let center = UNUserNotificationCenter.current()
        switch await center.notificationSettings().authorizationStatus {
        case .notDetermined:
            let granted = (try? await center.requestAuthorization(options: [.alert, .sound, .badge])) ?? false
            if granted { await registerAndWaitForToken() }
        case .denied:
            if let url = URL(string: UIApplication.openNotificationSettingsURLString) { await UIApplication.shared.open(url) }
        default:
            await registerAndWaitForToken()
        }
    }

    /// The push token needs the APNs token first, which arrives shortly after registering.
    private func registerAndWaitForToken() async {
        UIApplication.shared.registerForRemoteNotifications()
        for _ in 0..<20 where Messaging.messaging().apnsToken == nil {
            try? await Task.sleep(nanoseconds: 250_000_000)
        }
    }
}
