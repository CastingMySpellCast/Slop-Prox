# Proxmark Pocket R8 / ProGuard rules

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
