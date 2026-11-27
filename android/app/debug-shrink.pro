# The same separately compiled instrumentation APK runs against the v1.0 and v2.0 apps.
-dontobfuscate

# Keep Kotlin and the types the AndroidX test runner and Compose testing inspect at runtime.
-keep class kotlin.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class androidx.activity.** { *; }
-keep class androidx.lifecycle.** { *; }
-keep class androidx.compose.runtime.** { *; }
-keep class androidx.compose.ui.** { *; }
-keep class androidx.compose.animation.core.** { *; }
