plugins {
    id("com.android.application")
}

android {
    namespace = "io.github.najip.hyperlumen"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.najip.hyperlumen"
        minSdk = 33          // AGSL RuntimeShader needs Android 13; HyperOS 3 is Android 15/16
        targetSdk = 35
        // CI stamps these (build number, "0.2.0-canary-<commit>"); local builds use the defaults.
        versionCode = System.getenv("HL_VERSION_CODE")?.toIntOrNull() ?: 2
        versionName = System.getenv("HL_VERSION_NAME") ?: "0.2.0"
        // HyperOS 3 phones are arm64; DexKit's native library is only shipped for that.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // CI signs with the keystore from repo secrets when present, so updates install over
    // each other. Without the secrets it falls back to the debug key.
    val ks = System.getenv("HL_KEYSTORE")
    signingConfigs {
        if (ks != null && file(ks).exists()) {
            create("release") {
                storeFile = file(ks)
                storePassword = System.getenv("HL_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("HL_KEY_ALIAS")
                keyPassword = System.getenv("HL_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    // Lint can't see Xposed/HyperOS reflection and would block release builds on false alarms.
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // Modern Xposed API (LSPosed API 101+). Provided by the framework at runtime.
    compileOnly("io.github.libxposed:api:102.0.0")
    // LSPosed module service: lets this app write the remote preferences (vendored, see its README)
    implementation(project(":libxposed-service"))
    // Finds HyperOS classes/methods that moved between ROM versions (native, fast). Fallback only.
    implementation("org.luckypray:dexkit:2.3.0")
}
