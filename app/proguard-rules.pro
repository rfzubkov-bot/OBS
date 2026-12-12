# Google Play Services & ML Kit Code Scanner (GmsBarcodeScanning)
-keep class com.google.android.gms.common.api.internal.** { *; }
-keep class com.google.android.gms.internal.** { *; }
-keep class com.google.android.gms.dynamite.** { *; }
-keep class com.google.android.gms.tasks.** { *; }
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.vision.barcode.** { *; }
-keep class com.google.android.gms.vision.** { *; }
-keep class com.google.android.gms.common.** { *; }

-dontwarn com.google.android.gms.**
-dontwarn com.google.mlkit.**

# WorkManager keeps its jobs in a Room database and creates it by class name at
# startup (androidx.startup). R8 broke that lookup and the app crashed on launch.
-keep class androidx.work.impl.WorkDatabase { *; }
-keep class androidx.work.impl.WorkDatabase_Impl { *; }
-keep class * extends androidx.room.RoomDatabase { <init>(); }

# JSch (деплой по SSH) создаёт алгоритмы по имени класса.
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**
-dontwarn org.bouncycastle.**
-dontwarn org.ietf.jgss.**
-dontwarn org.newsclub.**
-dontwarn com.sun.jna.**
-dontwarn org.slf4j.**
-dontwarn org.apache.logging.**
-dontwarn javax.security.auth.**
