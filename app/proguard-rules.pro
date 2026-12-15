# kngoLauncher v3.0 R8 / ProGuard Keep Rules

# Preserve line numbers and annotations for structured Crash Reporting (ErrorDialogManager)
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# JNI Native Bridge & native methods (libjre_launcher.so)
-keep class com.example.engine.JvmBridge {
    *;
}
-keepclasseswithmembernames class * {
    native <methods>;
}

# Structured Error Reporting & Crash Serialization
-keep class com.example.ErrorCode { *; }
-keep class com.example.ErrorDialogManager { *; }
-keep class com.example.CrashReportRecord { *; }
-keep class com.example.CrashReportRecordJsonAdapter { *; }

# Moshi Codegen Adapters & JSON DTOs
-keep class com.example.data.model.** { *; }
-keep class com.example.data.remote.** { *; }
-keep class com.example.engine.GitHubReleaseDto* { *; }
-keep class com.example.engine.GitHubAssetDto* { *; }
-keep class com.example.ui.game.SavedTouchButtonsJson* { *; }
-keep class com.example.ui.game.SavedTouchButtonItem* { *; }
-keep class com.example.engine.RuntimeUrls { *; }
-keep class com.example.engine.VirtualWinPackageSpec { *; }
-keep class com.example.engine.VirtualWinEnvStatus { *; }
-keep class com.example.engine.VirtualWinEnvManager { *; }
-keep class com.example.engine.VirtualWinCommandSpec { *; }
-keep class com.example.engine.VirtualWinLauncher { *; }
-keep class com.example.engine.FabricInstaller { *; }
-keep class com.example.engine.FabricGameVersion { *; }
-keep class com.example.engine.FabricLoaderBuild { *; }
-keep class com.example.engine.FabricInstallResult { *; }
-keep class com.example.engine.ForgeInstaller { *; }
-keep class com.example.engine.ForgePromotionBuild { *; }
-keep class com.example.engine.ForgeInstallResult { *; }
-keep class com.example.ui.ModManagerDialog { *; }
-keep class com.example.ui.ModFileItem { *; }
-keep class com.example.ui.ModloaderInstallerDialog { *; }
-keep class com.example.engine.ModrinthBrowser { *; }
-keep class com.example.engine.ModrinthSearchResponseDto* { *; }
-keep class com.example.engine.ModrinthHitDto* { *; }
-keep class com.example.engine.ModrinthProjectVersionDto* { *; }
-keep class com.example.engine.ModrinthVersionFileDto* { *; }
-keep class com.example.engine.ModrinthFileHashesDto* { *; }
-keep class com.example.engine.ModrinthModItem { *; }
-keep class com.example.engine.ModrinthSearchPage { *; }
-keep class com.example.engine.ModrinthInstallResult { *; }

-keep @com.squareup.moshi.JsonClass class * { *; }
-keepclassmembers class * {
    @com.squareup.moshi.FromJson <methods>;
    @com.squareup.moshi.ToJson <methods>;
}
-keepclassmembers class *JsonAdapter {
    public <init>(...);
}

# Enums used in Intent extras, SharedPreferences, and Moshi JSON
-keepnames enum com.example.**
-keepclassmembers enum com.example.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Serializable payloads passed between Launcher (:main) and GameActivity (:game)
-keepclassmembers class * implements java.io.Serializable {
    static final long serialVersionUID;
    private static final java.io.ObjectStreamField[] serialPersistentFields;
    private void writeObject(java.io.ObjectOutputStream);
    private void readObject(java.io.ObjectInputStream);
    java.lang.Object writeReplace();
    java.lang.Object readResolve();
}

# Suppress benign warnings from optional/desktop transitive refs in OkHttp, Moshi, and Apache Compress
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement
-dontwarn com.google.errorprone.annotations.**
