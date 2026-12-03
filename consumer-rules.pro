# Self-contained R8 rules owned by :plugins:gkd (system component rules live in :platform:shell-components)
-keep class com.self.gkd.GkdPlugin { *; }
-keep,includedescriptorclasses @kotlinx.serialization.Serializable class com.self.gkd.** { *; }
