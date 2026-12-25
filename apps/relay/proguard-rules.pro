# EventBus
-keepattributes *Annotation*
-keepclassmembers class ** {
    @org.greenrobot.eventbus.Subscribe <methods>;
}
-keep enum org.greenrobot.eventbus.ThreadMode { *; }

# Keep `Companion` object fields of serializable classes.
# This avoids serializer lookup through `getDeclaredClasses` as done for named companion objects.
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}

# Keep `serializer()` on companion objects (both default and named) of serializable classes.
-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}

# Keep `INSTANCE.serializer()` of serializable objects.
-if @kotlinx.serialization.Serializable class ** {
    public static ** INSTANCE;
}
-keepclassmembers class <1> {
    public static <1> INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}

# Gson
-keep class org.fossify.commons.models.SimpleContact { *; }
-keep class org.fossify.messages.models.Attachment { *; }
-keep class org.fossify.messages.models.MessageAttachment { *; }

# ez-vcard's parameter registries use reflection to enumerate public constants
# and create runtime values for unknown TYPE/MEDIATYPE parameters.
-keepclassmembers,allowobfuscation class ezvcard.parameter.* extends ezvcard.parameter.VCardParameter {
    public static final <fields>;
    <init>(java.lang.String);
}

-keepclassmembers,allowobfuscation class ezvcard.parameter.* extends ezvcard.parameter.MediaTypeParameter {
    <init>(java.lang.String, java.lang.String, java.lang.String);
}

# Consumer rules from :android-core preserve JNA, Lazysodium, and persisted enum bindings.
-keep class in.relaysms.v2.MessagingService { *; }
-keep class in.relaysms.v2.sender.** { *; }
-keep class in.relaysms.v2.receiver.** { *; }
-keep class in.relaysms.v2.crypto.** { *; }
-keep class in.relaysms.v2.ui.** { *; }

# Keep org.fossify:mmslib components used for local MMS PDU download/send.
-keep class com.android.mms.** { *; }
-keep class com.klinker.android.send_message.** { *; }
-keep class com.google.android.mms.** { *; }

-dontwarn org.apache.http.**
-dontwarn android.net.**
# org.fossify:commons Reprint references legacy API-23 FingerprintManager (removed in compileSdk 37);
# Relay SMS runs exclusively on minSdk 34+ where BiometricPrompt / standard APIs apply.
-dontwarn android.hardware.fingerprint.**

# Keep Fossify commons base activities and configs to preserve package name checks in R8 builds
-keep class org.fossify.commons.activities.** { *; }
-keep class org.fossify.commons.helpers.BaseConfig { *; }




