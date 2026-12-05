# Keep Compose and Kotlin metadata intact for companion app
-dontwarn kotlin.**

# Enums are resolved by name from airdropctl JSON/state (valueOf / fromWire).
-keepclassmembers enum com.th0rgal.razrairdrop.** { *; }
# Activities/services/receivers named in the manifest are kept by AGP's generated rules.
-keepattributes SourceFile,LineNumberTable
