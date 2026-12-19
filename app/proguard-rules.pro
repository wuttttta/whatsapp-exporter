# BouncyCastle is used through its lightweight API only (no JCE provider registration), so R8
# may shrink it freely. It references optional classes that are not on Android:
-dontwarn javax.naming.**
-dontwarn org.bouncycastle.jsse.**
-dontwarn org.bouncycastle.jcajce.provider.**

# Never ship log calls: nothing here should write keys or messages to logcat anyway.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
}
