# Proxmark Pocket R8 / ProGuard rules

# Keep native JNI bridge class and all native method signatures expected by libpm3_jni.so
-keep class dev.proxmark.pocket.nativebridge.Pm3NativeBridge {
    *;
}

# Keep Pm3OutputListener and its onOutputBytes([BI)V callback invoked via JNI GetMethodID
-keep interface dev.proxmark.pocket.nativebridge.Pm3OutputListener {
    public void onOutputBytes(byte[], int);
}
-keep class * implements dev.proxmark.pocket.nativebridge.Pm3OutputListener {
    public void onOutputBytes(byte[], int);
}

# Preserve Android entry points and diagnostic enums serialized by name
-keep class dev.proxmark.pocket.PocketApplication
-keep class dev.proxmark.pocket.MainActivity
-keep class dev.proxmark.pocket.Pm3ForegroundService
-keep class dev.proxmark.pocket.Theme { *; }
-keep class dev.proxmark.pocket.ThemeStyle { *; }
-keep class dev.proxmark.pocket.TestKind { *; }
-keep class dev.proxmark.pocket.transport.TransportKind { *; }
-keep class dev.proxmark.pocket.tools.TagFamily { *; }
-keep class dev.proxmark.pocket.tools.TagFrequency { *; }
-keep class dev.proxmark.pocket.nfc.PocketHceService { *; }

# Keep source file names and line numbers for readable crash reports
-keepattributes SourceFile,LineNumberTable
