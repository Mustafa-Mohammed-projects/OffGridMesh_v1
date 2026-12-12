# Bouncy Castle (يُستخدم عبر الـ lightweight API)
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
# Room
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
