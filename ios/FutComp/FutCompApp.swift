import SwiftUI

@main
struct FutCompApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate   // Firebase + price alert notifications
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            ContentView()
        }
        .onChange(of: scenePhase) { phase in
            // app open ads: shown when you come back to the app after a while
            if phase == .active {
                AdManager.shared.appBecameActive()
                Task { await Plus.shared.refresh() }          // a subscription may have ended or renewed
            }
            if phase == .background { AdManager.shared.appWentToBackground() }
        }
    }
}
