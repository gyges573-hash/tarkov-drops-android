-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.tarkovdrops.auto.TarkovDropsApp { *; }
-keep class com.tarkovdrops.auto.service.DropsForegroundService { *; }
-keep class com.tarkovdrops.auto.service.DropsForegroundService$* { *; }
-keep class com.tarkovdrops.auto.ui.** { *; }
-keep class com.tarkovdrops.auto.webview.BackgroundWebView { *; }
-dontwarn kotlin.annotations.jvm.**
