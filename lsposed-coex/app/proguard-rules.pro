-dontobfuscate

# LSPosed loads this entry point from META-INF/xposed/java_init.list.
-keep class com.th0rgal.razrairdrop.coex.CoexModule {
    public <init>();
    public void onModuleLoaded(io.github.libxposed.api.XposedModuleInterface$ModuleLoadedParam);
    public void onPackageReady(io.github.libxposed.api.XposedModuleInterface$PackageReadyParam);
}
