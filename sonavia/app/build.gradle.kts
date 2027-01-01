plugins {
    id("com.android.application")
}

android {
    namespace = "com.arias.sonavia"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.arias.sonavia"
        minSdk = 26
        targetSdk = 36
        versionCode = 4
        versionName = "0.4"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // El motor OMEGA (GPL-3.0) vive en ../../motor y se enlaza como
    // fuentes, sin duplicar código.
    sourceSets {
        getByName("main") {
            java.srcDirs(
                "src/main/java",
                "../../motor/src/main/java"
            )
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Firma release: define tu propio keystore fuera del repo
            // (keystore.properties local, nunca versionado).
        }
    }

    lint {
        checkReleaseBuilds = true
        abortOnError = true
    }
}

dependencies {
    // AndroidX Media3 / ExoPlayer — Apache License 2.0 (ver NOTICE).
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
}
