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
        versionCode = 1
        versionName = "0.1.0"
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

// Launcher icon PNGs are binary and cannot ride every push road, so
// the master artwork also lives as base64 text in app/icon. When the
// mipmap PNGs are absent (fresh CI checkout), this task regenerates
// every density from that text before resources merge. Locally the
// generated PNGs already exist and the task is a no-op.
tasks.register("generateLauncherIcons") {
    val densities = mapOf(
        "mdpi" to 48, "hdpi" to 72, "xhdpi" to 96,
        "xxhdpi" to 144, "xxxhdpi" to 192
    )
    val resDir = layout.buildDirectory.dir("generated/launcherIcons/res").get().asFile
    val masterB64 = layout.projectDirectory.file("icon/ic_launcher_master.jpg.b64").asFile
    inputs.file(masterB64)
    outputs.files(densities.flatMap { (name, _) ->
        listOf(
            File(resDir, "mipmap-$name/ic_launcher.png"),
            File(resDir, "mipmap-$name/ic_launcher_round.png"),
            File(resDir, "mipmap-$name/ic_launcher_foreground.png")
        )
    })
    doLast {
        val targets = densities.flatMap { (name, _) ->
            listOf("ic_launcher.png", "ic_launcher_round.png", "ic_launcher_foreground.png")
                .map { File(resDir, "mipmap-$name/$it") }
        }
        val bytes = java.util.Base64.getMimeDecoder()
            .decode(masterB64.readText())
        val master = javax.imageio.ImageIO.read(bytes.inputStream())
        fun scaled(size: Int, ring: Boolean): java.awt.image.BufferedImage {
            val img = java.awt.image.BufferedImage(
                size, size, java.awt.image.BufferedImage.TYPE_INT_ARGB
            )
            val g = img.createGraphics()
            g.setRenderingHint(
                java.awt.RenderingHints.KEY_INTERPOLATION,
                java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR
            )
            g.setRenderingHint(
                java.awt.RenderingHints.KEY_ANTIALIASING,
                java.awt.RenderingHints.VALUE_ANTIALIAS_ON
            )
            val clip = java.awt.geom.RoundRectangle2D.Float(
                0f, 0f, size.toFloat(), size.toFloat(),
                size * 0.37f, size * 0.37f
            )
            g.clip = clip
            g.drawImage(master, 0, 0, size, size, null)
            g.clip = null
            if (ring) {
                val inset = size * 0.012f
                g.paint = java.awt.GradientPaint(
                    0f, size.toFloat(), java.awt.Color(0x12, 0xC2, 0xC8),
                    size.toFloat(), 0f, java.awt.Color(0xFF, 0x8A, 0x3D)
                )
                g.stroke = java.awt.BasicStroke(
                    maxOf(1f, size * 0.018f)
                )
                g.draw(
                    java.awt.geom.RoundRectangle2D.Float(
                        inset, inset, size - 2 * inset, size - 2 * inset,
                        size * 0.35f, size * 0.35f
                    )
                )
            }
            g.dispose()
            return img
        }
        for ((name, size) in densities) {
            val dir = File(resDir, "mipmap-$name").apply { mkdirs() }
            javax.imageio.ImageIO.write(
                scaled(size, true), "png", File(dir, "ic_launcher.png")
            )
            javax.imageio.ImageIO.write(
                scaled(size, true), "png", File(dir, "ic_launcher_round.png")
            )
            javax.imageio.ImageIO.write(
                scaled((size * 2.25).toInt(), false), "png",
                File(dir, "ic_launcher_foreground.png")
            )
        }
    }
}
tasks.matching {
    (it.name.startsWith("merge") || it.name.startsWith("compile") ||
        it.name.startsWith("process") || it.name.startsWith("package")) &&
        it.name.endsWith("Resources")
}.configureEach { dependsOn("generateLauncherIcons") }

android.sourceSets.getByName("main").res.srcDir(
    File(layout.buildDirectory.get().asFile, "generated/launcherIcons/res")
)
tasks.named("preBuild").configure { dependsOn("generateLauncherIcons") }
