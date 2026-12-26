// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import javax.imageio.ImageIO
import java.util.zip.ZipInputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Base64 chunk bundles (fonts and flags below): the chunk
// files must be exactly .00, .01, ... with no gap and no
// stray index. Reading until the first missing chunk, the
// old road, silently truncated the bundle at a gap and left
// only a hash mismatch to explain it. A missing first chunk
// or a gap now fails by name before any decode.
fun chunkedBase64(dir: File, prefix: String, label: String): String {
    check(dir.isDirectory) { "$label chunk directory $dir is missing" }
    val chunks = dir.listFiles().orEmpty()
        .filter { it.isFile && it.name.startsWith(prefix) }
        .associateBy { file ->
            val suffix = file.name.removePrefix(prefix)
            val index = suffix.toIntOrNull()
            check(index != null && suffix == "%02d".format(index)) {
                "$label chunk ${file.name} is not a numbered chunk"
            }
            index
        }
    check(chunks.isNotEmpty()) { "$label has no base64 chunks in $dir" }
    val expected = (0..chunks.keys.max()).toSet()
    check(chunks.keys == expected) {
        "$label base64 chunks have a gap: present ${chunks.keys.sorted()}, " +
            "expected ${expected.sorted()}"
    }
    return chunks.keys.sorted().joinToString("") { chunks.getValue(it).readText() }
}

// Generated files land only when their bytes change, so a
// configuration pass over an already correct tree does not
// churn timestamps and invalidate every resource task.
fun writeIfChanged(target: File, bytes: ByteArray) {
    if (target.isFile && target.readBytes().contentEquals(bytes)) return
    target.parentFile?.mkdirs()
    target.writeBytes(bytes)
}

// Base versionCode. The ABI splits add their offsets on top
// (arm64-v8a +1, armeabi-v7a +2, below); scripts/check-version.sh
// and scripts/verify-apk.sh read this base, so it is the one
// number a version bump edits, past both offsets of the last
// release.
val baseVersionCode = 34

android {
    namespace = "app.wayout"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.wayout"
        // Android 10 floor, set by the bundled cores, not by
        // the Kotlin code: the Aether, AndroidLibXrayLite
        // (libgojni.so) and Zeptun native libraries carry
        // Android API 29 in their ELF notes, so they do not
        // load below it, and VpnService.Builder.setMetered
        // plus isAlwaysOn and isLockdownEnabled are API 29
        // calls the service makes. Lowering this number
        // alone would claim an Android the cores cannot run
        // on; a lower floor needs cores rebuilt for that API
        // and proven on such a device. Recorded in
        // BatteryReliability, which guards its own later-API
        // diagnostics by exact level instead.
        minSdk = 29
        targetSdk = 35
        versionCode = baseVersionCode
        versionName = "0.9.20.2-beta"
        // Log header truth: exact build and core versions,
        // read from the one pins file and the CI commit, so
        // an exported log names its build without guessing.
        val pinsFile = rootProject.file("scripts/pins.env")
        check(pinsFile.isFile) {
            "scripts/pins.env is missing: core versions cannot be stamped"
        }
        val pins = pinsFile.readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .mapNotNull { line ->
                val eq = line.indexOf('=')
                if (eq <= 0) {
                    null
                } else {
                    line.substring(0, eq).trim() to
                        line.substring(eq + 1).trim().removeSurrounding("\"")
                }
            }.toMap()
        // A missing pin used to stamp "?" into the log header
        // and the bundled geo generation, where "?" then
        // compared as a real generation. Fail here, by name.
        val requiredPins = listOf(
            "AETHER_VERSION", "LIBV2RAY_VERSION",
            "ZEPTUN_VERSION", "HEV_VERSION",
        )
        val missingPins = requiredPins.filter { pins[it].isNullOrBlank() }
        check(missingPins.isEmpty()) {
            "scripts/pins.env is missing pin(s): ${missingPins.joinToString()}"
        }
        // Every stamped value is escaped as a Java string
        // literal: a quote, backslash or newline in the
        // commit environment or a pin must not break the
        // generated BuildConfig or smuggle code into it.
        fun quoted(value: String): String = buildString {
            append('"')
            for (c in value) {
                when (c) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (c.code < 0x20) {
                        append("\\u%04x".format(c.code))
                    } else {
                        append(c)
                    }
                }
            }
            append('"')
        }
        buildConfigField(
            "String", "BUILD_COMMIT",
            quoted(
                System.getenv("WAYOUT_BUILD_COMMIT")?.takeIf { it.isNotBlank() }
                    ?: System.getenv("GITHUB_SHA")?.takeIf { it.isNotBlank() }
                    ?: "local",
            ),
        )
        // Generation stamp for the geo files bundled inside
        // the AndroidLibXrayLite AAR assets: extraction compares
        // it against the standing set's stamp so an app update
        // carrying newer bundled geo replaces an extracted set,
        // never a downloaded one.
        buildConfigField(
            "String", "GEO_BUNDLED_GENERATION",
            quoted(pins.getValue("LIBV2RAY_VERSION")),
        )
        buildConfigField(
            "String", "CORE_VERSIONS",
            quoted(
                "aether " + pins.getValue("AETHER_VERSION") +
                    " xray " + pins.getValue("LIBV2RAY_VERSION") +
                    " zeptun " + pins.getValue("ZEPTUN_VERSION") +
                    " hev " + pins.getValue("HEV_VERSION"),
            ),
        )
        // No ndk abiFilters: AGP refuses abiFilters beside ABI
        // splits, and the splits below are the filter.
    }

    // Two APKs, one per ABI, no universal and no x86 (user
    // order, 2026-12-19: armv7 joins this publish). Every
    // bundled core publishes both ABIs at the pinned version,
    // so the splits only choose which native folder ships.
    // The ABI in each release asset name is what the in-app
    // update checker matches on.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    // Release signing, copied from HWA Converter: the workflow
    // decodes the keystore from the KEYSTORE_BASE64 secret into
    // app/release.keystore and passes the passwords as environment
    // variables. Without that file, every local build, the release
    // build type stays unsigned instead of failing, and debug builds
    // are never affected.
    signingConfigs {
        create("release") {
            storeFile = file("release.keystore")
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEY_PASSWORD")
        }
    }

    // Minification is off in both build types on purpose,
    // not by omission: no keep rules have been audited for
    // the bundled JNI cores and serialization, and the
    // known-working unshrunk shape is what every device
    // proof so far stands on. Turning R8 on is its own
    // change, with its own on-device proof, never a drive-by.
    buildTypes {
        getByName("debug") {
            isMinifyEnabled = false
        }
        getByName("release") {
            if (file("release.keystore").exists()) {
                signingConfig = signingConfigs.getByName("release")
                val missingSigningEnv = listOf(
                    "KEYSTORE_PASSWORD", "KEY_ALIAS", "KEY_PASSWORD",
                ).filter { System.getenv(it).isNullOrBlank() }
                if (missingSigningEnv.isNotEmpty()) {
                    logger.warn(
                        "WayOut: app/release.keystore exists but " +
                            missingSigningEnv.joinToString() +
                            " is not set, so release signing will fail.",
                    )
                }
            } else {
                // Loud, not silent: a release APK from this
                // tree is unsigned and cannot update an
                // installed signed WayOut. Debug and test
                // builds still run; only the release shape
                // carries this warning.
                logger.warn(
                    "WayOut: app/release.keystore is missing, so the " +
                        "release build type is UNSIGNED. Do not ship " +
                        "its APK as a WayOut release.",
                )
            }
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
    // Native libraries ship extracted, not loaded in place
    // from the APK: Aether is not a JNI library but a
    // standalone binary the app executes, and
    // AetherSupervisor spawns it by path from
    // applicationInfo.nativeLibraryDir (libaether.so). That
    // path is a real file only when the libraries are
    // extracted at install, which legacy packaging plus
    // android:extractNativeLibs in the manifest together
    // guarantee. The JNI cores (libgojni, Zeptun, hev) ride
    // the same extracted folder. Do not switch to
    // in-APK loading without another founded road for
    // executing Aether.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
    // The encrypted-DNS block and its list were removed
    // on 2026-12-26. The push road cannot delete repo
    // files, so the two asset shells stand empty in the
    // repo and are excluded here: no list ships.
    // AndroidSourceDirectorySet has no exclude method in
    // AGP 8.7, so the founded road is aapt's ignore
    // patterns. The default patterns stand first because
    // a non-empty list replaces them whole. Exact names
    // only: geoip, seed and flags assets are untouched.
    androidResources {
        ignoreAssetsPatterns += listOf(
            "!.svn", "!.git", "!.ds_store", "!*.scc",
            ".*", "<dir>_*", "!CVS", "!thumbs.db",
            "!picasa.ini", "!*~",
            "encrypted-dns-domains.txt",
            "encrypted-dns-ips.txt",
        )
    }
}

// Split versionCodes, PattNG's offsets: arm64-v8a base + 1,
// armeabi-v7a base + 2, so the two APKs of one version never
// share a code and neither reads as a downgrade of the other.
// The base is baseVersionCode at the top of this file, and
// the next release bumps the base past both offsets.
// scripts/verify-apk.sh computes the same expected code per
// ABI from that base, so a drift here fails the build guard.
androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            val abi = output.filters
                .find {
                    it.filterType ==
                        com.android.build.api.variant.FilterConfiguration
                            .FilterType.ABI
                }?.identifier
            val offset = when (abi) {
                "arm64-v8a" -> 1
                "armeabi-v7a" -> 2
                else -> 0
            }
            if (offset != 0) {
                output.versionCode.set(baseVersionCode + offset)
            }
        }
    }
}

// Launcher icons, self-healing. The icon PNGs reached the repo as
// base64 text inside .png files (binary files do not survive the
// text push road, and the largest were truncated at 65536 chars),
// so aapt2 packaged text and Android fell back to the default icon
// on device and on the APK file itself. The real PNG bytes live as
// text under app/icon/<density>/<name>.png.b64 and this decode writes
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
// Decode at configuration time, not in a task: a task writing
// into src/main/res races Gradle input snapshots of the resource
// tasks, and CI failed early with the repo text PNGs still in
// place. Running here guarantees real PNG bytes before any task
// reads the res tree. This is a known remaining shape, named
// plainly: moving icons, fonts and flags to generated source
// directories needs sourceSets exclusions for the placeholder
// files the push road carries in src, plus task wiring proven
// by a full build, and the generated res and assets paths are
// what the push road expects today. Until that move is proven
// whole, the pins below (PNG size and full decode, font and
// flag sha256, chunk contiguity, distinct flag names) fail the
// configuration loudly on any corrupt bundle, and unchanged
// outputs are not rewritten.
run {
    val iconDir = layout.projectDirectory.dir("icon")
    val resDir = layout.projectDirectory.dir("src/main/res")
    val pngSignature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
    launcherIconSizes.forEach { (density, sizes) ->
        val (legacySize, foregroundSize) = sizes
        mapOf(
            "ic_launcher.png" to legacySize,
            "ic_launcher_round.png" to legacySize,
            "ic_launcher_foreground.png" to foregroundSize,
            "ic_launcher_monochrome.png" to foregroundSize
        ).forEach { (name, expected) ->
            val encodedFile = iconDir.file("$density/$name.b64").asFile
            check(encodedFile.isFile) {
                "$density/$name.b64 is missing: launcher icon cannot be decoded"
            }
            val encoded = encodedFile.readText()
            val bytes = Base64.getMimeDecoder().decode(encoded)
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
            val decoded = ImageIO.read(ByteArrayInputStream(bytes))
            check(decoded != null && decoded.width == expected && decoded.height == expected) {
                "$density/$name decoded from base64 is a corrupt PNG"
            }
            writeIfChanged(resDir.file("$density/$name").asFile, bytes)
        }
    }
}

// Vazirmatn fonts, same self-healing road as the launcher icons:
// binary TTFs do not survive the text push road, so the real bytes
// live as base64 text chunks under app/font/<name>.ttf.b64.NN
// (chunked below the size where pushed text was truncated) and
// this decode writes them into res/font before any resource merge,
// validating the exact sha256 so a corrupt font fails the build
// loudly instead of shipping broken Persian text.
run {
    val fontDir = layout.projectDirectory.dir("font")
    val resFontDir = layout.projectDirectory.dir("src/main/res/font")
    mapOf(
        "vazirmatn_regular.ttf" to
            "ac74c5afbeec8c8284f60e0b87c1551f8dd2720b5c3c44a0d04efbcd964e1a41",
        "vazirmatn_medium.ttf" to
            "aefc0078da74a7f69a4bdafdf10b21ca142327e5aef13163854d59db8809eb28",
        "vazirmatn_bold.ttf" to
            "547eac7cc61797e2c0598e98587072835868968ef274031b12acda12c25b6e43"
    ).forEach { (name, expectedSha256) ->
        val encoded = chunkedBase64(fontDir.asFile, "$name.b64.", name)
        val bytes = Base64.getMimeDecoder().decode(encoded)
        val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        check(sha256 == expectedSha256) {
            "$name decoded from base64 chunks has sha256 $sha256, expected $expectedSha256"
        }
        writeIfChanged(resFontDir.file(name).asFile, bytes)
    }
}


// Exit-country flags, same self-healing road as the icons and
// fonts: 251 WebP files (yammadev/flag-icons, MIT, rasterized
// to 320px) ride as base64 text chunks of one stored zip under
// app/flags/, because binary files do not survive the text
// push road. This decode writes them into assets/flags before
// any resource merge, validating the exact zip sha256, the
// entry count and names, and every WebP signature, so a
// corrupt bundle fails the build loudly instead of shipping
// a card with missing flags.
run {
    val flagDir = layout.projectDirectory.dir("flags")
    val assetsFlags = layout.projectDirectory.dir("src/main/assets/flags")
    val encoded = chunkedBase64(flagDir.asFile, "flags.zip.b64.", "flags.zip")
    val zipBytes = Base64.getMimeDecoder().decode(encoded)
    val sha256 = MessageDigest.getInstance("SHA-256").digest(zipBytes)
        .joinToString("") { "%02x".format(it) }
    check(sha256 == "cdd20cb60da87751a129e96f4b9a70dc3889350cceb876c7a8f8c61749e4238b") {
        "flags.zip decoded from base64 chunks has sha256 $sha256"
    }
    assetsFlags.asFile.mkdirs()
    val written = mutableSetOf<String>()
    var count = 0
    ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
        var entry = zip.nextEntry
        while (entry != null) {
            check(entry.name.matches(Regex("[a-z]{2}\\.webp"))) {
                "unexpected flag entry ${entry.name}"
            }
            val bytes = zip.readBytes()
            check(
                bytes.size > 12 &&
                    String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                    String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP"
            ) { "${entry.name} decoded from flags.zip is not WebP" }
            // Distinct names, not just a distinct count: a
            // duplicated entry used to overwrite its twin,
            // pass the 251 count, and ship fewer flags.
            check(written.add(entry.name)) {
                "flags.zip repeats flag entry ${entry.name}"
            }
            writeIfChanged(assetsFlags.file(entry.name).asFile, bytes)
            count++
            entry = zip.nextEntry
        }
    }
    check(count == 251 && written.size == 251) {
        "flags.zip holds $count entries, ${written.size} distinct flags, expected 251"
    }
    // Stale cleanup: this directory is generated whole by
    // the decode above, so anything in it that this bundle
    // did not write is a leftover from an older bundle or
    // a stray file, and would otherwise ship in assets
    // beside the current flags forever.
    assetsFlags.asFile.listFiles()?.forEach { stale ->
        if (stale.name !in written) {
            check(stale.deleteRecursively()) {
                "stale flag file ${stale.name} could not be removed"
            }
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
    testImplementation("junit:junit:4.13.2")
    // Real org.json for unit tests: the android.jar stub throws.
    testImplementation("org.json:json:20240303")
}

