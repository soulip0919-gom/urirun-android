# WebView JS 브리지(@JavascriptInterface) 메서드가 난독화로 제거되지 않도록 유지
-keepclassmembers class com.urirun.app.MainActivity$AndroidBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface

# Health Connect / Kotlin coroutines 관련 경고 억제
-dontwarn kotlinx.coroutines.**
