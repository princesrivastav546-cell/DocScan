// :native — the DocScan native engine module.
// Kotlin JNI bridge (package com.akylas.documentscanner — the C++ binds to this
// class name, see docs/JNI-API.md) + C++ core in src/main/cpp (OpenCV + Tesseract).
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.docscan.nativelib"
    compileSdk = 34

    defaultConfig {
        minSdk = 24
        ndkVersion = "27.3.13750724"
        externalNativeBuild {
            cmake {
                cppFlags("-frtti", "-fexceptions")
                abiFilters("arm64-v8a", "armeabi-v7a")
                // c++_shared: the .so links the shared STL (see CMakeLists.txt).
                arguments(
                    "-DANDROID_STL=c++_shared",
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                    "-DANDROID_TOOLCHAIN=clang",
                    "-DDISABLE_SVE=0"
                )
                // QR support needs the zxing-cpp sources at native/src/main/cpp/zxingcpp
                // (see CMakeLists.txt); enable with -Pdocscan.withQRCode.
                if (project.hasProperty("docscan.withQRCode")) {
                    arguments("-DWITH_QRCODE=1")
                }
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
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
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    // CameraX: ImageProxy/ImageAnalysis for the live scanner (Phase 1), PreviewView for CropView.
    api("androidx.camera:camera-core:1.3.4")
    api("androidx.camera:camera-view:1.3.4")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.documentfile:documentfile:1.0.1")
}
