# AirPlay Receiver TV - release hardening: minimal keep rules for R8.
#
# The app has no reflection-based dispatch; only these paths rely on names/signatures:
#  - the JNI bridge (PlayFair): the native library resolves
#    Java_com_airplay_tv_protocol_fairplay_PlayFair_nativeDecrypt by class + method name.
#  - dd-plist builds the binary/XML property-list objects used by the protocol.
#  - components referenced from the AndroidManifest are kept automatically by AGP.
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }
-keep class com.airplay.tv.protocol.fairplay.PlayFair { *; }
-keep class com.dd.plist.** { *; }

# Keep line numbers for readable release crash reports.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
