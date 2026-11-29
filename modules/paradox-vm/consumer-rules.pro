# Paradox VM module ProGuard / R8 keep rules
-keep class app.lawnchair.paradox.vm.nativebridge.ParadoxVmJni { *; }
-keep class app.lawnchair.paradox.vm.service.IParadoxVmService { *; }
-keep class app.lawnchair.paradox.vm.service.IParadoxVmService$* { *; }
-keep class app.lawnchair.paradox.vm.service.ParadoxVmService { *; }
-keepattributes *Annotation*, InnerClasses
-keep,includedescriptorclasses class app.lawnchair.paradox.vm.model.**$$serializer { *; }
-keepclassmembers class app.lawnchair.paradox.vm.model.** {
    *** Companion;
}
-keepclasseswithmembers class app.lawnchair.paradox.vm.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}
