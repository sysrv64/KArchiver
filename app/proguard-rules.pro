# JNI bridge to native Rust library (libkarchiver.so)
-keep class com.kerneldroid.karchiver.data.RustBridge {
    *;
}
-keepclasseswithmembernames,includedescriptorclasses class com.kerneldroid.karchiver.data.RustBridge {
    native <methods>;
}
-dontwarn com.kerneldroid.karchiver.rust.**

# AIDL Binder interface and Shizuku privileged service
-keep interface com.kerneldroid.karchiver.data.elevation.IPrivilegedFS { *; }
-keep class com.kerneldroid.karchiver.data.elevation.IPrivilegedFS$* { *; }
-keep class com.kerneldroid.karchiver.data.elevation.PrivilegedFSService { *; }
-keep class rikka.shizuku.ShizukuProvider { *; }
-keep class kerneldroid.nightzuku.api.NightProvider { *; }
-keep class kerneldroid.nightzuku.api.NightClient { *; }
-keepnames class moe.shizuku.api.BinderContainer
-keepclassmembers class moe.shizuku.api.BinderContainer {
    public static final android.os.Parcelable$Creator CREATOR;
}

# Android entry points (Application, Activity, Foreground Service)
-keep class com.kerneldroid.karchiver.KArchiverApp { *; }
-keep class com.kerneldroid.karchiver.MainActivity { *; }
-keep class com.kerneldroid.karchiver.data.archive.ArchiveService { *; }

# Room entities, DAOs, and generated database implementations
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }
-keep @androidx.room.Database class * { *; }
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class * extends androidx.room.RoomDatabase$* { *; }

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.kerneldroid.karchiver.**$$serializer { *; }
-keepclassmembers class com.kerneldroid.karchiver.** {
    *** Companion;
}
-keepclasseswithmembers class com.kerneldroid.karchiver.** {
    kotlinx.serialization.KSerializer serializer(...);
}
