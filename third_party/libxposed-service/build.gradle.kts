// libxposed/service, built from its own sources, which are fetched into upstream/ for each
// build (nothing of it is kept in this repository). Its interface (AIDL) and service (Java)
// modules are one library here, because the published AAR is built with a newer Android Gradle
// Plugin and compileSdk than this project uses.
//
// Which commit of it a build uses is decided by .github/scripts/third_party.py (the newest
// one, or the last one that built); see README.md next to this file.
plugins {
    id("com.android.library")
}

if (!file("upstream/service/src/main/java").isDirectory) {
    throw GradleException(
        "third_party/libxposed-service/upstream is empty. Get it with: python3 .github/scripts/third_party.py prepare"
    )
}

android {
    namespace = "io.github.libxposed.service"
    compileSdk = 35

    defaultConfig {
        minSdk = 26
    }

    buildFeatures {
        aidl = true
    }

    sourceSets {
        getByName("main") {
            manifest.srcFile("upstream/service/src/main/AndroidManifest.xml")
            java.setSrcDirs(listOf("upstream/service/src/main/java"))
            aidl.setSrcDirs(listOf("upstream/interface/src/main/aidl"))
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.annotation:annotation:1.9.1")
    compileOnly("io.github.libxposed:annotation:1.0.0")
}
