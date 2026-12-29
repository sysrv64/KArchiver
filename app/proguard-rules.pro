# JNI bridge to native Rust library (libkarchiver_rs.so)
-keepclasseswithmembernames,includedescriptorclasses class com.kerneldroid.karchiver.data.RustBridge {
    native <methods>;
}
-dontwarn com.kerneldroid.karchiver.data.RustBridge
-keepclasseswithmembernames,includedescriptorclasses class com.kerneldroid.karchiver.data.search.SiftBridge {
    native <methods>;
}
-dontwarn com.kerneldroid.karchiver.data.search.SiftBridge

# AIDL Binder interface and Shizuku/Nightzuku privileged service
-keep interface com.kerneldroid.karchiver.data.elevation.IPrivilegedFS { *; }
-keep class com.kerneldroid.karchiver.data.elevation.IPrivilegedFS$* { *; }
-keep interface com.kerneldroid.karchiver.data.elevation.IDirectoryCursor { *; }
-keep class com.kerneldroid.karchiver.data.elevation.IDirectoryCursor$* { *; }
-keep class com.kerneldroid.karchiver.data.elevation.PrivilegedFSService { *; }
-keep class rikka.shizuku.ShizukuProvider { *; }
-keepnames class rikka.shizuku.ShizukuRemoteProcess
-keepclassmembers class rikka.shizuku.ShizukuRemoteProcess {
    public static final android.os.Parcelable$Creator CREATOR;
}
-keep class kerneldroid.nightzuku.api.NightProvider { *; }
-keep class kerneldroid.nightzuku.api.NightClient { *; }
-keepnames class moe.shizuku.api.BinderContainer
-keepclassmembers class moe.shizuku.api.BinderContainer {
    public static final android.os.Parcelable$Creator CREATOR;
}

# Native BCJ2 reads independently positioned extents through this callback.
-keepclassmembers class com.kerneldroid.karchiver.data.lowspace.SevenZBcj2Source {
    public int readAt(long, byte[], int, int);
}
