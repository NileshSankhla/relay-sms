-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
-keep class com.goterl.lazysodium.SodiumAndroid { *; }
-keep class com.goterl.lazysodium.Sodium { *; }
-keepclassmembers enum in.relaysms.v2.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keep enum in.relaysms.v2.config.AppMode { *; }
-keep enum in.relaysms.v2.crypto.KeyBacking { *; }
-keep enum in.relaysms.v2.crypto.WrappedKeyRole { *; }
-dontwarn java.awt.Component
-dontwarn java.awt.GraphicsEnvironment
-dontwarn java.awt.HeadlessException
-dontwarn java.awt.Window
