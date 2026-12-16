# Keep Compose and Kotlin metadata intact for companion app
-dontwarn kotlin.**

# Enums are resolved by name from airdropctl JSON/state (valueOf / fromWire).
-keepclassmembers enum com.th0rgal.razrairdrop.** { *; }
# Activities/services/receivers named in the manifest are kept by AGP's generated rules.
-keepattributes SourceFile,LineNumberTable

# LSPosed loads this entry point from META-INF/xposed/java_init.list.
-dontwarn io.github.libxposed.**
-keep class com.th0rgal.razrairdrop.coex.CoexModule {
    public <init>();
    public void onModuleLoaded(io.github.libxposed.api.XposedModuleInterface$ModuleLoadedParam);
    public void onPackageReady(io.github.libxposed.api.XposedModuleInterface$PackageReadyParam);
}
