-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-assumenosideeffects class android.util.Log {
    public static int d(...);
}
