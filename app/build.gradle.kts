plugins {
    id("com.android.application")
}

// The version line builds belong to. CI counts up from the newest release by itself (0.0.1 released ->
// the next builds are 0.0.2), so this only needs changing to start a new line, e.g. "0.1.0".
// Read by .github/scripts/base_version.sh: keep it on one line in exactly this form.
//
// Numbering was started again at 0.0.1 on 2026-12-10 (the builds before that were called 0.2.0). Only the name
// went back: versionCode is time based and keeps going up, so every new build still installs over any older one.
val baseVersion = "0.0.1"

android {
    namespace = "io.github.najip.hyperlumen"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.najip.hyperlumen"
        minSdk = 33          // AGSL RuntimeShader exists from Android 13. Whether a ROM is supported is asked at run time (hook/Ability)
        targetSdk = 35
        // CI stamps these (a time-based code, "v0.0.1-canary-<commit>"); local builds use the defaults.
        versionCode = System.getenv("HL_VERSION_CODE")?.toIntOrNull() ?: 2
        versionName = System.getenv("HL_VERSION_NAME") ?: "v$baseVersion-local"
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

    // BuildConfig.VERSION_CODE / VERSION_NAME: the hooks report which build each hooked app
    // loaded, so the settings app can tell when System UI or the launcher is still on an older one.
    buildFeatures {
        buildConfig = true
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
