# The separately built test APK calls the target's Kotlin runtime and internal
# fixture entry points. They are invisible to R8 when it shrinks the target.
# This file is used only for the isolated instrumentation build.
-keep class kotlin.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class com.snaix.pikpak.** { *; }
-keep class androidx.activity.** { *; }
-keep class androidx.appcompat.** { *; }
-keep class androidx.core.** { *; }
-keep class androidx.fragment.** { *; }
-keep class androidx.lifecycle.** { *; }
-keep class androidx.media3.** { *; }
-keep class androidx.preference.** { *; }
-keep class androidx.recyclerview.** { *; }
-keep class com.google.android.material.** { *; }
-keep class dev.oneuiproject.oneui.** { *; }
