# Flutter & App Entrypoints
-keep class io.flutter.app.** { *; }
-keep class io.flutter.plugin.** { *; }
-keep class io.flutter.util.** { *; }
-keep class io.flutter.view.** { *; }
-keep class io.flutter.embedding.** { *; }
-dontwarn com.google.android.play.core.**
-keep class app.videoprivate.video_private.MainActivity { *; }
-keep class app.videoprivate.video_private.TransferService { *; }
-keep class app.videoprivate.video_private.MediaSurfaceFactory { *; }
-keep class app.videoprivate.video_private.MediaSurface { *; }

# SQLCipher for Android (JNI native bindings)
-keep class net.zetetic.** { *; }
-keep class net.sqlcipher.** { *; }
-dontwarn net.zetetic.**

# Argon2kt + JNA (JNI native KDF bindings)
-keep class com.lambdapioneer.argon2kt.** { *; }
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.Structure {
    public <fields>;
    public <methods>;
}
-dontwarn com.sun.jna.**
-dontwarn java.awt.**

# SMBJ (SMB2 / SMB3 client) + BouncyCastle + MBassador event bus
-keep class com.hierynomus.** { *; }
-keep class net.engio.mbassy.** { *; }
-keep class org.bouncycastle.** { *; }
-dontwarn com.hierynomus.**
-dontwarn net.engio.mbassy.**
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn java.lang.management.**
-dontwarn org.slf4j.**

# media_kit / libmpv native bridge
-keep class com.alexmercerind.** { *; }
-dontwarn com.alexmercerind.**

# AndroidX Media3 (ExoPlayer + HLS extractors & decoders)
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**
