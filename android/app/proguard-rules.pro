# FutComp R8 rules. AdMob, UMP, AndroidX and Material ship their own rules.

# The site calls these from JavaScript (window.FutCompAndroid.shareImage); R8 must keep them by name.
-keepclassmembers class site.futcomp.app.MainActivity$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface
