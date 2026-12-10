# kotlinx.serialization DTOs from synckit-protocol
-keepclassmembers class dev.synckit.protocol.model.** { *** Companion; *; }
-keep,includedescriptorclasses class dev.synckit.protocol.model.**$$serializer { *; }
-keep class dev.synckit.android.SyncWorker
-keep class dev.synckit.android.AttachmentWorker
