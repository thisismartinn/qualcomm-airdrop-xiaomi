plugins {
    id("com.android.application")
}

android {
    namespace = "com.th0rgal.razrairdrop.coex"
    compileSdk = 35

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    defaultConfig {
        applicationId = "com.th0rgal.razrairdrop.coex"
        minSdk = 35
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += listOf("kotlin/**", "META-INF/*.kotlin_module")
        }
    }
}

dependencies {
    implementation("org.luckypray:dexkit:2.3.1")
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.0.21")
    compileOnly("io.github.libxposed:api:102.0.0")
}
