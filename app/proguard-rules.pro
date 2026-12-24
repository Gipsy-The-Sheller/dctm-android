# Keep the WebView JavaScript bridge methods.
-keepclassmembers class org.gipsythesheller.dctm.MainActivity$DctmBridge {
    @android.webkit.JavascriptInterface <methods>;
}
