plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.wayout"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.wayout"
        minSdk = 29
        targetSdk = 35
        versionCode = 2
        versionName = "0.1.1"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        getByName("debug") {
            isMinifyEnabled = false
        }
        getByName("release") {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        buildConfig = true
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation(files("libs/libv2ray.aar"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("androidx.core:core:1.13.1")
    // QR scanner, PattNG's set (libs.versions.toml: camerax 1.6.2,
    // zxing core 3.5.4). PattNG takes camera-compose for its Compose
    // viewfinder; WayOut is Views, so camera-view's PreviewView takes
    // that seat. Named adaptation: camerax 1.6.2 requires compileSdk
    // 36 and AGP 8.9.1, while this project and its CI are pinned to
    // compileSdk 35, AGP 8.7.3 and Gradle 8.9, so the same camera set
    // is taken at 1.5.3, the newest line whose AAR metadata fits
    // (minCompileSdk 35, min AGP 8.6.0) with the same API surface.
    implementation("androidx.camera:camera-core:1.5.3")
    implementation("androidx.camera:camera-camera2:1.5.3")
    implementation("androidx.camera:camera-lifecycle:1.5.3")
    implementation("androidx.camera:camera-view:1.5.3")
    implementation("com.google.zxing:core:3.5.4")
}

