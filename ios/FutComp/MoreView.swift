import SwiftUI

/// Native "More" screen: help, contact, social, legal and the EA statement.
struct MoreView: View {
    let open: (String) -> Void
    @Environment(\.dismiss) private var dismiss

    private var version: String {
        let v = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "1.0"
        let b = Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? "1"
        return "Version \(v) (\(b))"
    }

    var body: some View {
        NavigationStack {
            List {
                Section("Plus") {
                    row("Price alerts", icon: "bell.badge", path: "/alerts/")
                    row(Plus.shared.adFree ? "FutComp Plus (your plan)" : "FutComp Plus (no ads)", icon: "star", path: "/alerts/#plus")
                }
                Section("FutComp") {
                    row("Guides", icon: "book", path: "/guides/")
                    row("How to use FutComp", icon: "questionmark.circle", path: "/howto/")
                    row("FAQ", icon: "text.bubble", path: "/faq/")
                    row("Contact us", icon: "envelope", path: "/contact/")
                }
                Section("Follow") {
                    Link(destination: URL(string: "https://x.com/futcomp_")!) {
                        Label("Follow @futcomp_ on X", systemImage: "at")
                    }
                }
                Section("Legal") {
                    row("Privacy policy", icon: "hand.raised", path: "/privacy/")
                    row("Terms & conditions", icon: "doc.text", path: "/terms/")
                    if AdManager.shared.privacyOptionsRequired {
                        Button { AdManager.shared.showPrivacyOptions() } label: {
                            Label("Privacy choices (ads)", systemImage: "slider.horizontal.3").foregroundStyle(.primary)
                        }
                    }
                }
                Section {
                    NativeAdCard()
                        .listRowInsets(EdgeInsets())
                        .listRowBackground(Color.clear)
                }
                Section {
                    Text(Brand.disclaimer).font(.footnote).foregroundStyle(Brand.muted)
                    Text(version).font(.footnote).foregroundStyle(Brand.muted)
                }
            }
            .navigationTitle("More")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss() }
                }
            }
        }
        .tint(Brand.accent)
    }

    private func row(_ title: String, icon: String, path: String) -> some View {
        Button { open(path) } label: {
            Label(title, systemImage: icon).foregroundStyle(.primary)
        }
    }
}
