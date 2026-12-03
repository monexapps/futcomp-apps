import SwiftUI

/// The app: futcomp.site in one web view, with a native tab bar and a native "More" screen.
struct ContentView: View {
    @StateObject private var web = WebController()
    @State private var showMore = false

    var body: some View {
        VStack(spacing: 0) {
            ZStack {
                WebView(webView: web.webView)
                if web.isOffline {
                    OfflineView(retry: web.retry)
                }
            }
            BannerSlot()
            TabBar(currentPath: web.path, select: { web.open(path: $0) }, more: { showMore = true })
        }
        .background(Brand.background.ignoresSafeArea())
        .preferredColorScheme(.dark)
        .sheet(isPresented: $showMore) {
            MoreView(open: { path in
                showMore = false
                web.open(path: path)
            })
        }
    }
}

/// Bottom tab bar. Tabs open sections of the site; the highlighted one follows the page you are on.
struct TabBar: View {
    let currentPath: String
    let select: (String) -> Void
    let more: () -> Void

    private struct Item: Identifiable {
        let id: String
        let title: String
        let icon: String
        let path: String
    }

    private let items = [
        Item(id: "players", title: "Players", icon: "list.bullet.rectangle", path: "/"),
        Item(id: "chemarize", title: "Chemarize", icon: "sportscourt", path: "/chemarize/"),
        Item(id: "squadarize", title: "Squadarize", icon: "person.3.fill", path: "/squadarize/"),
        Item(id: "gallery", title: "Gallery", icon: "square.grid.3x3.fill", path: "/gallery/"),
    ]

    private func isActive(_ item: Item) -> Bool {
        if item.path == "/" {
            return currentPath == "/" || currentPath.hasPrefix("/player/")
        }
        if item.path == "/squadarize/" {
            return currentPath.hasPrefix("/squadarize") || currentPath.hasPrefix("/team-builder")
        }
        return currentPath.hasPrefix(item.path)
    }

    var body: some View {
        VStack(spacing: 0) {
            Rectangle().fill(Brand.border).frame(height: 0.5)
            HStack(spacing: 0) {
                ForEach(items) { item in
                    Button { select(item.path) } label: {
                        TabLabel(title: item.title, icon: item.icon, active: isActive(item))
                    }
                }
                Button(action: more) {
                    TabLabel(title: "More", icon: "ellipsis.circle", active: false)
                }
            }
            .padding(.top, 6)
            .padding(.bottom, 2)
        }
        .background(Brand.bar.ignoresSafeArea(edges: .bottom))
    }
}

private struct TabLabel: View {
    let title: String
    let icon: String
    let active: Bool

    var body: some View {
        VStack(spacing: 3) {
            Image(systemName: icon).font(.system(size: 19, weight: .semibold))
            Text(title).font(.system(size: 10, weight: .semibold))
        }
        .foregroundStyle(active ? Brand.accent : Brand.muted)
        .frame(maxWidth: .infinity)
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(active ? .isSelected : [])
    }
}

/// Shown when the site can't be reached.
struct OfflineView: View {
    let retry: () -> Void

    var body: some View {
        VStack(spacing: 14) {
            Image(systemName: "wifi.slash").font(.system(size: 40)).foregroundStyle(Brand.muted)
            Text("You're offline").font(.title3.bold())
            Text("FutComp needs a connection for live prices and player data.")
                .font(.subheadline).foregroundStyle(Brand.muted).multilineTextAlignment(.center)
            Button("Try again", action: retry)
                .buttonStyle(.borderedProminent).tint(Brand.accent)
        }
        .padding(32)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Brand.background)
    }
}
