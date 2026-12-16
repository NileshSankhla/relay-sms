# Consumer rules from :android-core preserve JNA, Lazysodium, and persisted enum bindings.

-keep class in.relaysms.v2.RelayApplication { *; }
-keep class in.relaysms.v2.MainActivity { *; }
-keep class in.relaysms.v2.MessagingService { *; }
-keep class in.relaysms.v2.sender.** { *; }
-keep class in.relaysms.v2.receiver.** { *; }

# Keep org.fossify:mmslib components used for local MMS PDU download/send in Sender mode.
-keep class com.android.mms.** { *; }
-keep class com.klinker.android.send_message.** { *; }
-keep class com.google.android.mms.** { *; }

-dontwarn org.apache.http.**
-dontwarn android.net.**
-dontwarn android.hardware.fingerprint.**
