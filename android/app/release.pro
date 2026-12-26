# Native methods and structures are resolved by name through JNA.
-keep class com.sun.jna.** { *; }
-keep class com.goterl.lazysodium.** { *; }
# JNA also ships window helpers for desktop Java. Android has no AWT.
-dontwarn java.awt.Component
-dontwarn java.awt.GraphicsEnvironment
-dontwarn java.awt.HeadlessException
-dontwarn java.awt.Window
# Keep enum names used by previously stored account settings and wire values.
-keepclassmembers enum chat.zurill.** { *; }

# Fail the build if a debug entry point is retained in the optimized program.
-checkdiscard class chat.zurill.android.account.LocalWorkspaceKt
-checkdiscard class chat.zurill.server.Demo**
-checkdiscard class chat.zurill.core.MemoryFiles
-checkdiscard class chat.zurill.android.account.SessionModel {
    *** openLocal*(...);
}
