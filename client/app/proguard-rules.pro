# R8 rules. isMinifyEnabled is false in both build types today (see build.gradle.kts for why), so
# these are dormant: they describe what must survive the moment shrinking is switched on.
#
# The engine is C++ that finds Java members by name at runtime:
#   cpp/samp/java/jniutil.cpp  GetObjectClass(activity) + GetMethodID for showLoadingScreen,
#                              hideLoadingScreen, setPauseState, showDialog, exitGame,
#                              showEditObject, hideEditObject
#   cpp/samp/java/*            fields of NvAPKFile / NvUtil config
# Renaming any of those, or the activity that owns them, is a release-only crash.

-keep class com.nvidia.devtech.** { *; }

-keep class com.wardrumstudios.utils.** { *; }

-keep class com.gta.game.* { *; }

# Activities whose members native code looks up by name.
-keep class com.rockstargames.gtasa.** { *; }

-keep class com.rockstargames.oswrapper.** { *; }

-keep class com.ferzdevzgta.game.SAMP { *; }

# Keeps the JNI symbol names of every `native` declaration.
-keepclasseswithmembers,allowoptimization class * {
    native <methods>;
}

# androidx.core's FileProvider and lifecycle callbacks are referenced from the manifest; keep the
# component classes themselves reachable.
-keep class androidx.core.content.FileProvider { *; }

-dontwarn javax.servlet.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
