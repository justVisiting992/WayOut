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
        versionCode = 3
        versionName = "0.1.2"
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

// Launcher icons, self-healing. The icon PNGs reached the repo as
// base64 text inside .png files (binary files do not survive the
// text push road, and the largest were truncated at 65536 chars),
// so aapt2 packaged text and Android fell back to the default icon
// on device and on the APK file itself. The real PNG bytes live as
// text under app/icon/<density>/<name>.png.b64 and this task writes
// them over the res PNGs before any resource merge, validating the
// PNG signature and dimensions so a bad icon fails the build loudly
// instead of silently shipping the default icon again.
val launcherIconSizes = mapOf(
    "mipmap-mdpi" to (48 to 108),
    "mipmap-hdpi" to (72 to 162),
    "mipmap-xhdpi" to (96 to 216),
    "mipmap-xxhdpi" to (144 to 324),
    "mipmap-xxxhdpi" to (192 to 432)
)
val decodeLauncherIcons by tasks.registering {
    val iconDir = layout.projectDirectory.dir("icon")
    val resDir = layout.projectDirectory.dir("src/main/res")
    inputs.files(
        launcherIconSizes.keys.flatMap { density ->
            listOf("ic_launcher.png", "ic_launcher_round.png", "ic_launcher_foreground.png")
                .map { iconDir.file("$density/$it.b64").asFile }
        }
    )
    outputs.files(
        launcherIconSizes.keys.flatMap { density ->
            listOf("ic_launcher.png", "ic_launcher_round.png", "ic_launcher_foreground.png")
                .map { resDir.file("$density/$it").asFile }
        }
    )
    doLast {
        val pngSignature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
        launcherIconSizes.forEach { (density, sizes) ->
            val (legacySize, foregroundSize) = sizes
            mapOf(
                "ic_launcher.png" to legacySize,
                "ic_launcher_round.png" to legacySize,
                "ic_launcher_foreground.png" to foregroundSize
            ).forEach { (name, expected) ->
                val encoded = iconDir.file("$density/$name.b64").asFile.readText()
                val bytes = java.util.Base64.getMimeDecoder().decode(encoded)
                check(bytes.size > 24 && bytes.copyOfRange(0, 8).contentEquals(pngSignature)) {
                    "$density/$name decoded from base64 is not a PNG"
                }
                check(String(bytes, 12, 4, Charsets.US_ASCII) == "IHDR") {
                    "$density/$name decoded from base64 has no IHDR chunk"
                }
                fun intAt(offset: Int): Int =
                    ((bytes[offset].toInt() and 0xFF) shl 24) or
                        ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
                        ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
                        (bytes[offset + 3].toInt() and 0xFF)
                check(intAt(16) == expected && intAt(20) == expected) {
                    "$density/$name is ${intAt(16)}x${intAt(20)}, expected ${expected}x$expected"
                }
                // Signature and header alone pass a truncated
                // file: decode the whole PNG so corrupt image
                // data fails here, not as a silent default icon.
                val decoded = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(bytes))
                check(decoded != null && decoded.width == expected && decoded.height == expected) {
                    "$density/$name decoded from base64 is a corrupt PNG"
                }
                val target = resDir.file("$density/$name").asFile
                target.parentFile.mkdirs()
                target.writeBytes(bytes)
            }
        }
    }
}
tasks.matching {
    it.name == "preBuild" ||
        (it.name.startsWith("merge") && it.name.endsWith("Resources")) ||
        (it.name.startsWith("process") && it.name.endsWith("Resources"))
}.configureEach { dependsOn(decodeLauncherIcons) }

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

