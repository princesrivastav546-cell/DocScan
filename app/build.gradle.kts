// :app — the DocScan Android app (skeleton: temporary home screen, Phase 1 builds the real UI).
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.docscan.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.docscan.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 10
        versionName = "2.0.0"
        // Multidex is REQUIRED: the counted method total of the declared
        // dependencies alone is ~90,700 (pdfbox-android ~9k, BouncyCastle
        // bcprov/bcpkix/bcutil ~32k, Material ~10k, kotlin-stdlib ~10k,
        // CameraX + AppCompat + core + Coil + Room + protobuf ...), far over
        // the 65,536 single-dex limit, and minify is off so nothing is
        // stripped. Without this, D8 fails assembleDebug with "Cannot fit
        // requested classes in a single dex file". minSdk 24 >= 21, so ART
        // handles multidex natively — no support library needed.
        multiDexEnabled = true
    }

    buildFeatures {
        // SettingsActivity reads BuildConfig.VERSION_NAME; AGP 8.x does not
        // generate BuildConfig by default.
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Debug-signed on purpose: personal install only, never for the Play Store.
            // A real release keystore is a Phase 5 job.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        jvmToolchain(17)
    }
}

dependencies {
    implementation(project(":native"))

    // CameraX (scanner UI, Phase 1)
    implementation("androidx.camera:camera-camera2:1.3.4")
    implementation("androidx.camera:camera-lifecycle:1.3.4")
    implementation("androidx.camera:camera-view:1.3.4")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Declared now, used in later phases (no code uses them yet in the skeleton):
    implementation("androidx.room:room-runtime:2.6.1")          // document store (Phase 2)
    implementation("androidx.datastore:datastore-preferences:1.1.1") // settings (Phase 2)
    implementation("io.coil-kt:coil:2.7.0")                     // page thumbnails (Phase 2)
    // pdfbox-android 2.0.27.0 on Maven Central under group com.tom-roush
    // (HYPHEN in the group id; the Java package stays com.tom_roush.pdfbox).
    // The underscore group com.tom_roush does not exist — CI runs #5/#7
    // failed resolving it. Verified via Maven Central docs 2026-12-05.
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")      // PDF tools, Apache-2.0 (Phase 2)
}
