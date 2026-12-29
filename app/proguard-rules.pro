# Keep Falcon manifest components explicitly safe under R8
-keep class dev.falcon.app.FalconApp { *; }
-keep class dev.falcon.app.MainActivity { *; }
-keep class dev.falcon.app.ShareActivity { *; }
-keep class dev.falcon.app.CookieLoginActivity { *; }
-keep class dev.falcon.app.DownloadService { *; }
-keep class dev.falcon.app.FalconTileService { *; }
-keep class dev.falcon.app.ApkFileProvider { *; }

# Keep youtubedl-android (library, common, ffmpeg) + Jackson + Apache Commons Compress (ZipExtraField reflection)
-keep class com.yausername.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keep class org.apache.commons.compress.** { *; }
-keep class org.apache.commons.io.** { *; }

-keepattributes Signature
-keepattributes *Annotation*
-keepattributes EnclosingMethod

-keepclasseswithmembernames class * {
    native <methods>;
}

-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

-dontwarn kotlin.**
-dontwarn com.fasterxml.jackson.**
-dontwarn org.apache.commons.**
-dontwarn java.nio.file.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn org.tukaani.xz.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.brotli.dec.**
