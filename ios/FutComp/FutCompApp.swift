import SwiftUI

@main
struct FutCompApp: App {
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            ContentView()
        }
        .onChange(of: scenePhase) { phase in
            // app open ads: shown when you come back to the app after a while
            if phase == .active { AdManager.shared.appBecameActive() }
            if phase == .background { AdManager.shared.appWentToBackground() }
        }
    }
}
