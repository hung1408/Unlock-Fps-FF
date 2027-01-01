# Keep Shizuku AIDL and UserService classes
-keep class com.unlockfps.ff.ShellUserService { *; }
-keep class com.unlockfps.ff.IShellService** { *; }
-keep class com.unlockfps.ff.AdbHelperMain { *; }

# Keep SPAKE2 JNI and Conscrypt classes for built-in Wireless ADB
-keep class io.github.muntashirakon.crypto.spake2.** { *; }
-keepclassmembers class io.github.muntashirakon.crypto.spake2.** {
    native <methods>;
}
-keep class org.conscrypt.** { *; }
-dontwarn org.conscrypt.**
