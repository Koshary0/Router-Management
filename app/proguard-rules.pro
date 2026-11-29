# ================= BouncyCastle (legacy TLS engine) =================
# The whole BC provider/JSSE stack is used reflectively and by service
# registration, so keep it entirely.
-keep class org.bouncycastle.** { *; }
-keep interface org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**

# ================= OkHttp / Okio =================
# OkHttp ships its own consumer rules; these are the standard additions
# recommended by Square for R8 full mode.
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-keep class okio.** { *; }
-keep class kotlin.** { *; }
-dontwarn kotlin.**

# Platform calls OkHttp detects reflectively (kept optional).
-dontwarn com.android.org.conscrypt.**
-dontwarn org.apache.hc.**

# ================= Jetpack Compose =================
# Compose libraries ship consumer ProGuard rules; only silence the
# optional-dependency warnings R8 may emit for them.
-dontwarn androidx.compose.**

# ================= AndroidX Security (EncryptedSharedPreferences) =================
# Backed by Google Tink; keep its protobuf-generated and keyset classes.
-keep class com.google.crypto.tink.** { *; }
-dontwarn com.google.crypto.tink.**
-keep class androidx.security.crypto.** { *; }

# ================= Misc optional annotations =================
-dontwarn javax.annotation.**
-dontwarn org.jetbrains.annotations.**
