# Extra rules for the fast head-unit dev build (-PfiorinoUnitBuild). The build is still debuggable
# and signed with the debug key; R8 only removes unused code and resources. Names are kept so logs
# and stack traces stay readable and reflection by name keeps working.
-dontobfuscate

# JNI: native code looks these classes up by name and calls back into them.
-keep class com.andrerinas.openheadunit.connection.usb.UsbNative { *; }
-keep class com.andrerinas.openheadunit.connection.bluetooth.xyauto.XyAutoMediaSession { *; }
-keep class com.andrerinas.openheadunit.decoder.audio.TimeStretchEngine { *; }
-keep class com.andrerinas.openheadunit.decoder.audio.AAudioPcmOutput { *; }
-keep class com.andrerinas.openheadunit.device.AdayoMcuGearSource { *; }
-keep class com.shilapi.xcertplay.** { *; }
-keep class com.yusufcelik.carplayui.** { *; }
-keepclasseswithmembers class * { native <methods>; }

# Microntek / Adayo vendor binders and reflection on framework classes.
-keep class com.andrerinas.openheadunit.fiorino.** { *; }
-keep class com.andrerinas.openheadunit.device.** { *; }
-keep class com.adayo.** { *; }
-dontwarn com.adayo.**

# Shizuku, libsu, dexmaker (runtime subclassing), AIDL stubs.
-keep class rikka.shizuku.** { *; }
-keep class com.topjohnwu.superuser.** { *; }
-keep class com.android.dx.** { *; }
-keep class com.android.dex.** { *; }
-dontwarn com.android.dx.**
-keep class com.andrerinas.openheadunit.IShizuku** { *; }
-keep class com.andrerinas.openheadunit.IWifiScanControl** { *; }
-keep class com.andrerinas.openheadunit.connection.wifi.scan.** { *; }

# OTA / remote control entry points are declared in the manifest, but keep them explicitly.
-keep class com.andrerinas.openheadunit.utils.ota.** { *; }

# Pure-JVM Bluetooth stack and shared contract.
-keep class com.andrerinas.openheadunit.btstack.** { *; }
-dontwarn **

# Hot-loaded btstack dex (see BtStackLoader): it contains no Kotlin stdlib, so R8 must not strip any of it from the app.
-keep class kotlin.** { *; }
