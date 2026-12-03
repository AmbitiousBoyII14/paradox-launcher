# Paradox VM graft — keep rules.
#
# The engine is not a normal library: it resolves guest classes, hooks framework methods by name and
# reaches into Android internals reflectively. Anything renamed or stripped here fails at runtime, not
# at build time, so the whole namespace is kept wholesale instead of trying to be clever.

-keep class com.paradox.vm.** { *; }
-keep interface com.paradox.vm.** { *; }
-keepclassmembers class com.paradox.vm.** { *; }

# Stub activities and the launcher-host entry point are started by name from the manifest and from the
# engine's own intent builders.
-keep class com.paradox.vm.launcherhost.** { *; }

# Hidden-API bypass and the reflection helpers the hooks rely on.
-keep class org.lsposed.hiddenapibypass.** { *; }
-dontwarn org.lsposed.hiddenapibypass.**

# Keep annotations/signatures the engine reads at runtime.
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
