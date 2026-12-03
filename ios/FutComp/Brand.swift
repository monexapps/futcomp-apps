import SwiftUI

/// FutComp colours (match futcomp.site).
enum Brand {
    static let background = Color(red: 15 / 255, green: 15 / 255, blue: 18 / 255)
    static let bar = Color(red: 20 / 255, green: 20 / 255, blue: 24 / 255)
    static let border = Color(red: 42 / 255, green: 42 / 255, blue: 49 / 255)
    static let accent = Color(red: 124 / 255, green: 58 / 255, blue: 237 / 255)
    static let muted = Color(red: 156 / 255, green: 163 / 255, blue: 175 / 255)
    static let uiBackground = UIColor(red: 15 / 255, green: 15 / 255, blue: 18 / 255, alpha: 1)

    static let site = "futcomp.site"
    /// EA's required statement for projects that show EA game content.
    static let disclaimer = "FutComp is not endorsed by or affiliated with EA or its licensors. EA SPORTS FC, FC 27 and Ultimate Team are trademarks of Electronic Arts Inc."
}
