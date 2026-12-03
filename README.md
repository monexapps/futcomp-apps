# FutComp store apps

Both apps show futcomp.site, so every website update reaches the apps instantly — no app update needed
unless the app shell itself changes.

## Android (Google Play)

**What it is:** a native Android app with one WebView showing futcomp.site, plus native parts: a bottom tab
bar (Players, Chemarize, Squadarize, Gallery, More), a native More sheet (Guides, help, contact, X, legal),
AdMob ads with Google's consent form, share sheet for squad images, and outside links opening in the browser.
(Versions before 1.1 were a Trusted Web Activity; that is no longer used.)
Package: `site.futcomp.app` · version 1.2.0 (versionCode 8) · targets Android 16 (API 36), min Android 6.
The website's code is in the `monexapps/futcomp` repo (branch `new-branch`), deployed on the server at
`/var/www/html/futcomp`.

Files (copied to `/var/www/html/futcomp/dist/apps/` after a build):
- `FutComp-<version>.aab` — upload this to Google Play (Play only accepts .aab).
- `FutComp-<version>.apk` — install directly on a phone or emulator to test.

### Test on your phone
1. Copy the .apk to the phone (or `adb install -r FutComp-<version>.apk`).
2. Open it: FutComp with the bottom tab bar. If FutComp from Google Play is installed, uninstall it first
   (different signing key).

### Publish on Google Play
1. Play Console → Create app → name **FutComp**, App, Free.
2. Release → Testing → Internal testing → Create release → upload `FutComp-1.0.0.aab`.
   Accept **Play App Signing** when asked (Google holds the final signing key; ours is the upload key).
3. Accept **Play App Signing** (Google holds the final signing key; ours is the upload key, see below).
   The website's `/.well-known/assetlinks.json` (`ANDROID_CERT_SHA256` in the website's `server.py`) only
   mattered for the old Trusted Web Activity version.
4. Store listing: name "FutComp", short description, screenshots, icon (512px), feature graphic,
   privacy policy URL https://futcomp.site/privacy/ , category Sports, content rating questionnaire,
   Data safety form (the site uses Google Analytics and ads), target audience 13+.
5. Description must include: "FutComp is not endorsed by or affiliated with EA or its licensors."

### Signing key (KEEP SAFE)
- Upload key: `/root/futcomp-apps/keys/futcomp-upload.jks`, passwords in
  `/root/futcomp-apps/android/keystore.properties`. Back both up somewhere private (not the website,
  not git). Every future update must be signed with it (Google can reset a lost upload key, but it is slow).

### Build a new version
```
cd /root/futcomp-apps/android
# bump versionCode (and versionName) in app/build.gradle first
ANDROID_HOME=/opt/android-sdk ./gradlew --no-daemon bundleRelease assembleRelease
# outputs: app/build/outputs/bundle/release/app-release.aab, app/build/outputs/apk/release/app-release.apk
```

## iOS (App Store)

**What it is:** a SwiftUI app with one web view showing futcomp.site, plus native parts so it is more
than a website in a frame (Apple guideline 4.2): native tab bar (Players, Chemarize, Squadarize, Gallery, More; Guides is on More),
native More screen (help, contact, X, legal, EA statement), pull to refresh, swipe back/forward,
offline screen, outside links open in Safari, downloads/squad images open the iOS share sheet, and the
site's alerts/prompts (e.g. naming a saved squad) as native dialogs.

Bundle ID: `site.futcomp.app` · version 1.0.0 (build 3) · iOS 16+ · iPhone, portrait.
Needs **Xcode 16 or newer** (the project uses folder-synced groups).

### Run it
1. Unzip `FutComp-iOS-Xcode.zip` on your Mac and open `FutComp.xcodeproj`.
2. Select the **FutComp** target → Signing & Capabilities → tick *Automatically manage signing* and
   pick your **Team** (your Apple Developer account).
3. Choose an iPhone simulator (or your iPhone) at the top and press ▶ Run.
   Debug builds can be inspected from Safari → Develop → [device] → FutComp.

### Things to test
- Tabs switch sections; the active tab follows the page.
- Squad → Save: a native "Name this squad" box appears; 📂 My squads lists saved squads (Load, Rename, Delete).
- Inside the app the site's header, footer and explanatory text are hidden (tool only).
- Chemarize → Share → Download: the iOS share sheet appears with the squad image.
- Tap the X icon / Chrome extension links: they open in Safari.
- Airplane mode → pull down to refresh: "You're offline" with Try again.

### Submit
Product → Archive → Distribute App → App Store Connect. In App Store Connect: name "FutComp",
subtitle (no "EA"/"FIFA"), category Sports, privacy policy URL, App Privacy answers (the site uses
Google Analytics and ads), age rating, screenshots (6.9" and 6.5" iPhone), and the line
"FutComp is not endorsed by or affiliated with EA or its licensors." in the description.
