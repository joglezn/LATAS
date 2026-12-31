import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

// ---------------------------------------------------------------------------
// Native build orchestration (llama.cpp + whisper.cpp)
//
// Both vendored subprojects bundle their own copy of ggml whose CMake target
// names collide, so they cannot live in a single CMake project. Each one is
// configured/built as its own CMake project here, and the resulting .so files
// are exposed to AGP through a jniLibs source directory, which guarantees they
// are packaged into the APK. (The previous ExternalProject + IMPORTED target
// setup never packaged the libraries and the app crashed with
// UnsatisfiedLinkError when starting the service.)
// ---------------------------------------------------------------------------

val latasAbi = "arm64-v8a"
val latasMinSdk = 28
val latasJniLibsRoot = File(buildDir, "generated/latas_jnilibs")

val latasSdkDir = File(
    System.getenv("ANDROID_HOME")
        ?: System.getenv("ANDROID_SDK_ROOT")
        ?: File(rootDir, "local.properties").takeIf { it.exists() }?.let { props ->
            props.readLines().firstOrNull { it.startsWith("sdk.dir") }
                ?.substringAfter('=')?.replace("\\:", ":")?.replace("\\\\", "\\")
        }
        ?: error("Android SDK not found (set ANDROID_HOME or sdk.dir in local.properties)")
)
val latasNdkDir = File(latasSdkDir, "ndk/28.2.13676358")
val latasCmakeBinDir = File(latasSdkDir, "cmake/3.22.1/bin")
val latasIsWindows = System.getProperty("os.name").lowercase().contains("windows")
val latasCmakeExe = File(latasCmakeBinDir, if (latasIsWindows) "cmake.exe" else "cmake")
val latasNinjaExe = File(latasCmakeBinDir, if (latasIsWindows) "ninja.exe" else "ninja")

// Edition: "github" (default: everything, including the NPU text plugin that the app downloads and filters the user can turn off) or "play"
// (for stores that forbid downloading executable code: no NPU text, content filters always on). Build it with -Platas.edition=play.
val latasEdition: String = ((findProperty("latas.edition") as String?) ?: "github").lowercase().also {
    require(it == "github" || it == "play") { "latas.edition must be github or play, not $it" }
}
val latasPlay = latasEdition == "play"
// Bundle for Play (-Platas.playPad=true): the Whisper model travels in an install-time asset pack (:whisper_pack), not in the base module.
val latasPlayPad = latasPlay && (findProperty("latas.playPad") as String?) == "true"

// Qualcomm AI Runtime SDK (QAIRT) for NPU image generation. Optional: set
// latas.qnnSdk=/path/to/qairt/2.51.0.260929 in gradle.properties (or -P, or the
// QNN_SDK_ROOT environment variable). Without it the app builds and runs as before,
// just without the NPU option. See README "Image generation on the NPU".
// The Play edition NEVER includes Qualcomm software: the SDK is ignored there even if the property or QNN_SDK_ROOT is set, so no QNN library, Qualcomm
// licence file or NPU image model support can end up in a bundle published on Google Play.
val latasQnnSdk: File? = (if (latasPlay) null else ((findProperty("latas.qnnSdk") as String?) ?: System.getenv("QNN_SDK_ROOT")))
    ?.takeIf { it.isNotBlank() }
    ?.let { File(it) }
    ?.takeIf { File(it, "include/QNN/QnnInterface.h").exists() }
// Hexagon generations with published SD 1.5 NPU models: 8 Gen 2, 8 Gen 3, 8 Elite, 8 Elite Gen 5.
val latasHexagonArchs = listOf(73, 75, 79, 81)


fun registerNativeSubproject(prefix: String, subprojectDir: String, soFileName: String, extraArgs: List<String> = emptyList(), packagedAs: String = soFileName) {
    val nativeBuildDir = File(buildDir, "latas_native/$prefix/$latasAbi")

    val configure = tasks.register<Exec>("latas${prefix}Configure") {
        group = "latas"
        description = "Configure the $subprojectDir CMake subproject"
        outputs.file(File(nativeBuildDir, "build.ninja"))
        inputs.property("extraArgs", extraArgs.joinToString(" "))
        commandLine(
            latasCmakeExe.absolutePath,
            "-S", File(projectDir, "src/main/cpp/$subprojectDir").absolutePath,
            "-B", nativeBuildDir.absolutePath,
            "-G", "Ninja",
            "-DCMAKE_MAKE_PROGRAM=${latasNinjaExe.absolutePath}",
            "-DCMAKE_TOOLCHAIN_FILE=${File(latasNdkDir, "build/cmake/android.toolchain.cmake").absolutePath}",
            "-DANDROID_ABI=$latasAbi",
            "-DANDROID_PLATFORM=android-$latasMinSdk",
            "-DANDROID_STL=c++_static",
            "-DCMAKE_BUILD_TYPE=Release",
            *extraArgs.toTypedArray()
        )
    }

    val build = tasks.register<Exec>("latas${prefix}Build") {
        group = "latas"
        description = "Compile $soFileName"
        dependsOn(configure)
        // Ninja itself is incremental; always let it decide what to rebuild.
        outputs.upToDateWhen { false }
        commandLine(latasCmakeExe.absolutePath, "--build", nativeBuildDir.absolutePath, "--parallel")
    }

    tasks.register<Copy>("latas${prefix}Package") {
        group = "latas"
        description = "Copy $soFileName into the jniLibs source dir for APK packaging"
        dependsOn(build)
        from(File(nativeBuildDir, soFileName))
        rename { if (it == soFileName) packagedAs else it }
        into(File(latasJniLibsRoot, latasAbi))
    }
}

registerNativeSubproject("Llama", "llama_subproject", "liblatas_llama.so", listOf("-DLATAS_PLAY=${if (latasPlay) "ON" else "OFF"}"))
// Same engine for CPUs without i8mm (dotprod + fp16 only). Only the CPU kernels differ; libggml-base.so is the same file in both builds.
registerNativeSubproject(
    "LlamaCompat", "llama_subproject", "liblatas_llama.so",
    listOf("-DLATAS_PLAY=${if (latasPlay) "ON" else "OFF"}", "-DLATAS_ARM_ARCH=armv8.2-a+dotprod+fp16"),
    packagedAs = "liblatas_llama_compat.so"
)

// libggml-base.so (ggml's core, built from the sources in this repository): shared so the Hexagon plugin that llama.cpp
// publishes can load against the same ggml. The plugin itself is downloaded by the app, it is not in the APK.
val latasGgmlBase = tasks.register<Copy>("latasGgmlBase") {
    group = "latas"
    description = "Copy libggml-base.so into the APK"
    dependsOn("latasLlamaBuild")
    from(File(buildDir, "latas_native/Llama/$latasAbi/bin")) { include("libggml-base.so") }
    into(File(latasJniLibsRoot, latasAbi))
    // Older builds packaged llama.cpp's NPU kernels here; they are downloaded by the app now and must not travel in the APK.
    doFirst { File(latasJniLibsRoot, latasAbi).listFiles { f -> f.name.startsWith("libggml-htp-") }?.forEach { it.delete() } }
}

registerNativeSubproject("Whisper", "whisper_subproject", "liblatas_whisper.so")

// ---------------------------------------------------------------------------
// TinyASR (unofficial Android bindings, Apache-2.0): optional second voice engine next to Whisper. The Rust library is built with cargo for
// aarch64-linux-android (needs `rustup target add aarch64-linux-android`), then a small JNI library links it. Without cargo on the build machine
// the engine is simply left out (the app hides the option); the GitHub release workflow installs the target.
// ---------------------------------------------------------------------------
val latasTinyasrDir = File(projectDir, "src/main/cpp/tinyasr-c2e03f2")
val latasHasCargo = try {
    ProcessBuilder("cargo", "--version").redirectErrorStream(true).start().let { it.inputStream.readBytes(); it.waitFor() == 0 }
} catch (_: Exception) { false }
val latasTinyasrLib = File(buildDir, "latas_cargo/aarch64-linux-android/release/libtinyasr.a")
if (latasHasCargo) {
    val ndkBin = File(latasNdkDir, "toolchains/llvm/prebuilt").listFiles()?.firstOrNull()?.let { File(it, "bin") }
    // Installs the Rust target if rustup is there (a no-op when it already is); without rustup cargo must already have the target.
    val rustTarget = tasks.register<Exec>("latasTinyasrRustTarget") {
        group = "latas"
        isIgnoreExitValue = true
        commandLine("rustup", "target", "add", "aarch64-linux-android")
        doFirst {
            val hasRustup = try { ProcessBuilder("rustup", "--version").redirectErrorStream(true).start().let { it.inputStream.readBytes(); it.waitFor() == 0 } } catch (_: Exception) { false }
            if (!hasRustup) commandLine("cargo", "--version")
        }
    }
    val cargo = tasks.register<Exec>("latasTinyasrCargo") {
        group = "latas"
        dependsOn(rustTarget)
        description = "Build libtinyasr.a (Rust) for Android arm64"
        workingDir = latasTinyasrDir
        inputs.dir(File(latasTinyasrDir, "src"))
        inputs.file(File(latasTinyasrDir, "Cargo.toml"))
        outputs.file(latasTinyasrLib)
        environment("CARGO_TARGET_DIR", File(buildDir, "latas_cargo").absolutePath)
        if (ndkBin != null) {
            val clang = File(ndkBin, "aarch64-linux-android$latasMinSdk-clang" + if (latasIsWindows) ".cmd" else "").absolutePath
            environment("CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER", clang)
            environment("CC_aarch64_linux_android", clang)
            environment("AR_aarch64_linux_android", File(ndkBin, "llvm-ar" + if (latasIsWindows) ".exe" else "").absolutePath)
        }
        commandLine("cargo", "build", "--release", "--locked", "--features", "c-api", "--target", "aarch64-linux-android")
    }
    registerNativeSubproject(
        "Tinyasr", "tinyasr_subproject", "libtinyasr_jni.so",
        listOf("-DTINYASR_SRC=${latasTinyasrDir.absolutePath}", "-DTINYASR_LIB=${latasTinyasrLib.absolutePath}")
    )
    tasks.named("latasTinyasrConfigure") { dependsOn(cargo) }
} else {
    logger.lifecycle("LATAS: cargo not found, building without the TinyASR voice engine")
}

// TinyASR models (Telegram, Apache-2.0) bundled in the APK: the English/Spanish/Italian/Portuguese pack, the Silero VAD (MIT) and the language
// identifier. Fixed commit of github.com/dkaraush/tinyasr and SHA-256 of each file (same commit as the vendored library).
val latasTinyasrCommit = "c2e03f26442ab2e4b9e14c3919a85eede2f86d84"
val latasTinyasrModels = mapOf(
    "en-es-it-pt.tzf.gz" to "7f2dcfcf16abd076769291aff538afa48ae08697c1ec69b90c7b9896f28b2e20",
    "silero_vad.onnx.gz" to "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13",
    "tinylid.bin.gz" to "3c5a84e8ef21c8245f07a9fe1f3ea2c0bf1366b2a2db7ecc26668d491ecf8e79"
)
val latasTinyasrAssets = File(rootDir, ".latas-cache/assets/tinyasr")
val latasDownloadTinyasr = tasks.register("latasDownloadTinyasr") {
    group = "latas"
    description = "Download the TinyASR models into the bundled assets (once, checked against SHA-256)"
    outputs.dir(latasTinyasrAssets)
    onlyIf { latasHasCargo }
    doLast {
        latasTinyasrAssets.mkdirs()
        fun sha256(f: File) = MessageDigest.getInstance("SHA-256").let { md ->
            f.inputStream().use { i -> val b = ByteArray(1 shl 16); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
            md.digest().joinToString("") { "%02x".format(it) }
        }
        for ((name, hash) in latasTinyasrModels) {
            // Saved as *.packed: the Android asset merger unzips files ending in .gz by itself, which would store them 37 MB uncompressed.
            val f = File(latasTinyasrAssets, "$name.packed")
            if (f.exists() && sha256(f) == hash) continue
            val url = "https://raw.githubusercontent.com/dkaraush/tinyasr/$latasTinyasrCommit/models/$name"
            logger.lifecycle("LATAS: downloading $url")
            val tmp = File(latasTinyasrAssets, "$name.part")
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 30_000
            conn.readTimeout = 60_000
            try {
                if (conn.responseCode != 200) error("HTTP ${conn.responseCode} downloading $url")
                conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it, 1 shl 20) } }
            } finally {
                conn.disconnect()
            }
            if (sha256(tmp) != hash) { tmp.delete(); error("SHA-256 mismatch for $name") }
            if (!tmp.renameTo(f)) error("Could not move ${tmp.name} into place")
        }
    }
}
registerNativeSubproject(
    "Sd", "sd_subproject", "liblatas_sd.so",
    listOf("-DQNN_SDK_ROOT=${latasQnnSdk?.absolutePath ?: ""}")
)

// QNN runtime for the NPU: copied from the SDK into the APK (object code incorporated in
// the app, as the Qualcomm license requires), plus Qualcomm's license and notices.
val latasQnnAssetsRoot = File(buildDir, "generated/latas_qnn_assets")
val latasQnnLibs = tasks.register<Copy>("latasQnnLibs") {
    group = "latas"
    description = "Copy the QNN HTP runtime libraries from the QAIRT SDK into the APK"
    into(File(latasJniLibsRoot, latasAbi))
    latasQnnSdk?.let { sdk ->
        from(File(sdk, "lib/aarch64-android")) {
            include("libQnnHtp.so", "libQnnSystem.so")
            latasHexagonArchs.forEach { include("libQnnHtpV${it}Stub.so") }
        }
        latasHexagonArchs.forEach { arch ->
            from(File(sdk, "lib/hexagon-v$arch/unsigned")) {
                include("libQnnHtpV$arch.so", "libQnnHtpV${arch}Skel.so")
            }
        }
    }
}
// The repository's NOTICE file travels inside the APK too, so the app shows exactly the text of the repository
// (export control, restricted uses, third-party code) under "Licencias y avisos".
val latasNoticeAssetsRoot = File(buildDir, "generated/latas_notice_assets")
val latasNoticeAsset = tasks.register<Copy>("latasNoticeAsset") {
    group = "latas"
    description = "Ship the repository's NOTICE file in the APK"
    from(File(rootDir, "NOTICE"))
    from(File(rootDir, "PRIVACY.md"))
    rename { if (it == "PRIVACY.md") "PRIVACY.txt" else "NOTICE.txt" }
    into(File(latasNoticeAssetsRoot, "licenses"))
}
// Full texts of the third-party licences (MIT, Apache-2.0, BSD-3-Clause) travel inside the APK as well: the licences of the code that
// is compiled into the app ask for their notice to accompany it. Sources: licenses/ (BSD-3 texts of the upscaler) and each vendored tree.
val latasThirdPartyLicences = tasks.register<Copy>("latasThirdPartyLicences") {
    group = "latas"
    description = "Ship the third-party licence texts in the APK"
    into(File(latasNoticeAssetsRoot, "licenses/third-party"))
    from(File(rootDir, "licenses")) { include("*.txt") }
    val cpp = File(projectDir, "src/main/cpp")
    from(File(cpp, "llama.cpp-b12611/LICENSE")) { rename { "LLAMA-CPP-MIT.txt" } }
    from(File(cpp, "whisper.cpp-1.7.4/LICENSE")) { rename { "WHISPER-CPP-MIT.txt" } }
    from(File(cpp, "sd.cpp-src/LICENSE")) { rename { "STABLE-DIFFUSION-CPP-MIT.txt" } }
    from(File(cpp, "opencl_deps/OpenCL-Headers/LICENSE")) { rename { "OPENCL-HEADERS-APACHE-2.0.txt" } }
    from(File(cpp, "opencl_deps/OpenCL-ICD-Loader/LICENSE")) { rename { "OPENCL-ICD-LOADER-APACHE-2.0.txt" } }
}
val latasQnnNotices = tasks.register<Copy>("latasQnnNotices") {
    group = "latas"
    description = "Ship Qualcomm's license and notices with the QNN runtime"
    into(File(latasQnnAssetsRoot, "licenses/qnn"))
    latasQnnSdk?.let { sdk -> from(sdk) { include("LICENSE.pdf", "NOTICE.txt", "QNN_NOTICE.txt") } }
}

// ---------------------------------------------------------------------------
// Whisper voice model bundled in the APK (assets/whisper/<model>.bin).
// Downloaded once on the build machine and cached in <root>/.latas-cache
// (git-ignored), so it survives "clean" and the phone never downloads it.
// Change with -Platas.whisperModel=ggml-small-q5_1.bin (or gradle.properties).
// base-q5_1 (57 MB) is smaller than tiny (75 MB) and much better in Spanish.
// ---------------------------------------------------------------------------
val latasWhisperModel = (findProperty("latas.whisperModel") as String?) ?: "ggml-base-q5_1.bin"
val latasAssetsRoot = File(rootDir, ".latas-cache/assets")
val latasWhisperFile = File(latasAssetsRoot, "whisper/$latasWhisperModel")

val latasDownloadWhisper = tasks.register("latasDownloadWhisper") {
    group = "latas"
    description = "Download $latasWhisperModel into the bundled assets (once)"
    outputs.file(latasWhisperFile)
    doLast {
        val dir = latasWhisperFile.parentFile
        dir.mkdirs()
        // Only one model in the APK: drop any other cached one.
        dir.listFiles()?.filter { it.name != latasWhisperFile.name }?.forEach { it.delete() }
        if (latasWhisperFile.exists() && latasWhisperFile.length() > 1_000_000) return@doLast

        val url = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/$latasWhisperModel"
        logger.lifecycle("LATAS: downloading $url")
        val tmp = File(dir, "$latasWhisperModel.part")
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connectTimeout = 30_000
        conn.readTimeout = 60_000
        try {
            if (conn.responseCode != 200) error("HTTP ${conn.responseCode} downloading $url")
            conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it, 1 shl 20) } }
        } finally {
            conn.disconnect()
        }
        if (tmp.length() < 1_000_000) {
            tmp.delete()
            error("Downloaded Whisper model is too small; check $url")
        }
        if (!tmp.renameTo(latasWhisperFile)) error("Could not move ${tmp.name} into place")
    }
}

android {
    namespace = "com.localai.latas"
    // The NDK the native code is built with. Without it AGP cannot find the strip tool: the libraries were packaged with all their debug
    // information (liblatas_sd.so was 309 MB) and no native symbols were handed to Google Play.
    ndkVersion = "28.2.13676358"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.localai.latas"
        // Side-by-side test build (-Platas.appIdSuffix=.dev): installs next to the Play/closed-test app
        // without touching it (separate data, own label).
        val idSuffix = (findProperty("latas.appIdSuffix") as String?).orEmpty()
        // Test builds only: models live in Downloads/LATAS/models (all-files access), shared between test builds. Never in a store build.
        buildConfigField("boolean", "SHARED_MODELS", if (idSuffix.isNotEmpty()) "true" else "false")
        manifestPlaceholders["sharedModelsPermission"] = if (idSuffix.isNotEmpty()) "android.permission.MANAGE_EXTERNAL_STORAGE" else "android.permission.INTERNET"
        manifestPlaceholders["appLabel"] = if (idSuffix.isNotEmpty()) "LATAS dev" else "@string/app_name"
        if (idSuffix.isNotEmpty()) applicationIdSuffix = idSuffix
        minSdk = 28
        targetSdk = 36
        versionCode = 16
        // Public numbering starts at 0.x (first public beta). versionCode is an internal counter that only has to grow: it only goes up (6 was the
        // first test build, 7 the second, 8 the third, 9 the fourth, 10 the fifth, 11 the sixth, 12 the eighth: beta.7 was tagged without raising it, 13 and 14 the semantic-search test builds, 15 the TinyASR one, 16 with dictation in the chat) so that phones with test builds can update without uninstalling (Android refuses a lower versionCode).
        versionName = "0.1.0-beta.8"
        buildConfigField("boolean", "EDITION_PLAY", latasPlay.toString())
        // A label for test builds (-Platas.build=108), shown in /stats so it is clear which APK is installed.
        buildConfigField("String", "TEST_BUILD", "\"" + ((findProperty("latas.build") as String?) ?: "dev") + "\"")

        ndk {
            abiFilters.add("arm64-v8a")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    if (latasPlayPad) assetPacks += listOf(":whisper_pack")

    // Google Play only allows REQUEST_IGNORE_BATTERY_OPTIMIZATIONS for some kinds of apps: the Play edition does not declare it. Its manifest is
    // the repository's one without that permission (written to build/ when Gradle configures the project).
    if (latasPlay) {
        val src = File(projectDir, "src/main/AndroidManifest.xml").readText()
        val withoutBattery = src.replace(Regex("""[ \t]*<uses-permission android:name="android\.permission\.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" />\r?\n"""), "")
        check(withoutBattery != src) { "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS not found in AndroidManifest.xml" }
        val out = File(buildDir, "generated/latas_manifest/AndroidManifest.xml")
        out.parentFile.mkdirs()
        out.writeText(withoutBattery)
        sourceSets.getByName("main").manifest.srcFile(out)
    }

    signingConfigs {
        // The standard Android debug key, kept in the repository on purpose: debug APKs from any
        // machine then share one signature, so installing a new build over the old one works and
        // the downloaded models survive. Release builds must use their own private key.
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        // Release key: PRIVATE, never in the repository. Give it with -Platas.keystore=/path/to/release.jks (or LATAS_KEYSTORE) and
        // the passwords with -Platas.keystorePassword / -Platas.keyAlias / -Platas.keyPassword (or LATAS_KEYSTORE_PASSWORD,
        // LATAS_KEY_ALIAS, LATAS_KEY_PASSWORD). Without it `assembleRelease` makes an UNSIGNED apk. See BUILDING.md.
        create("release") {
            val ks = (findProperty("latas.keystore") as String?) ?: System.getenv("LATAS_KEYSTORE")
            if (!ks.isNullOrBlank()) {
                storeFile = file(ks)
                storePassword = (findProperty("latas.keystorePassword") as String?) ?: System.getenv("LATAS_KEYSTORE_PASSWORD")
                keyAlias = (findProperty("latas.keyAlias") as String?) ?: System.getenv("LATAS_KEY_ALIAS")
                keyPassword = (findProperty("latas.keyPassword") as String?) ?: System.getenv("LATAS_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("release") {
            isDebuggable = false
            // No shrinking: the native code reaches Kotlin by name (JNI) and Room generates classes.
            isMinifyEnabled = false
            // Native debug symbols (function names) go inside the bundle so that Play can read native crashes; SYMBOL_TABLE is small (FULL would be huge).
            ndk { debugSymbolLevel = "SYMBOL_TABLE" }
            val hasKey = !((findProperty("latas.keystore") as String?) ?: System.getenv("LATAS_KEYSTORE")).isNullOrBlank()
            if (hasKey) signingConfig = signingConfigs.getByName("release")
        }
    }

    sourceSets {
        named("main") {
            jniLibs.srcDir(latasJniLibsRoot)
            if (!latasPlayPad) assets.srcDir(latasAssetsRoot)
            assets.srcDir(latasQnnAssetsRoot)
            assets.srcDir(latasNoticeAssetsRoot)
        }
    }

    androidResources {
        // Keep the Whisper model uncompressed: faster first-run extraction and
        // lets the app read its size with AssetManager.openFd().
        noCompress += "bin"
        noCompress += "packed"
        // The NPU upscaler models only run on the QNN runtime, which the Play edition does not include: leave them out of that bundle.
        if (latasPlay) ignoreAssetsPattern = "!upscaler:!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~"
    }

    packaging {
        jniLibs {
            // Installed as real files: the NPU (DSP) loads libQnnHtpV*Skel.so from the
            // app's native library directory through ADSP_LIBRARY_PATH.
            useLegacyPackaging = true
            // Qualcomm's binaries (the Skel ones are Hexagon code) must not be stripped.
            keepDebugSymbols += listOf("**/libQnnHtp*.so", "**/libQnnSystem.so")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

tasks.named("preBuild") {
    dependsOn("latasLlamaPackage", "latasLlamaCompatPackage", "latasWhisperPackage", "latasSdPackage", latasQnnLibs, latasQnnNotices, latasNoticeAsset, latasThirdPartyLicences, latasGgmlBase, latasDownloadWhisper)
    if (latasHasCargo) dependsOn("latasTinyasrPackage", latasDownloadTinyasr)
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.6.2")
    implementation("com.google.android.material:material:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Segmentation models for photo masks (PhotoMask.kt). LiteRT is the TensorFlow Lite runtime; Apache-2.0. Pinned to 1.4.1 (2.x pulls Kotlin 2 libraries, Guava and Play AI delivery): one libtensorflowlite_jni.so for arm64 (4.3 MB), 16 KB aligned.
    implementation("com.google.ai.edge.litert:litert:1.4.1")

    val roomVersion = "2.6.1"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    // Reads the text of PDFs added as offline knowledge (Apache-2.0).
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    ksp("androidx.room:room-compiler:$roomVersion")
    // QR code to pair two phones: zxing core draws and reads it (Apache-2.0); CameraX only gives it the camera frames (Apache-2.0). No Google Play services.
    implementation("com.google.zxing:core:3.5.3")
    val cameraxVersion = "1.3.4"
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")
}

// The NPU text plugin that the app downloads must match the ggml in this repository: assets/hexagon-plugin.json records which
// llama.cpp builds do (tools/pin_hexagon_plugin.py). Fails the build when ggml changed and the range was not recalculated.
val latasCheckHexagonPlugin = tasks.register("latasCheckHexagonPlugin") {
    group = "latas"
    description = "Check that hexagon-plugin.json still describes the bundled ggml"
    doLast {
        val script = File(rootDir, "tools/pin_hexagon_plugin.py")
        // python3 on Linux/macOS, python or the py launcher on Windows. A candidate only counts if it really runs Python
        // (the Microsoft Store stub for python3 exits non-zero without running anything).
        fun runPy(cmd: List<String>, out: ByteArrayOutputStream): Int? = try {
            exec {
                commandLine(cmd)
                standardOutput = out
                errorOutput = out
                isIgnoreExitValue = true
            }.exitValue
        } catch (e: Exception) {
            null
        }
        val python = listOf(listOf("python3"), listOf("python"), listOf("py", "-3")).firstOrNull {
            runPy(it + listOf("-c", "import sys"), ByteArrayOutputStream()) == 0
        }
        if (python == null) {
            logger.warn("latasCheckHexagonPlugin skipped (no working python3/python/py found)")
        } else {
            val out = ByteArrayOutputStream()
            val code = runPy(python + listOf("-I", script.absolutePath, "--check"), out) ?: 1
            if (code != 0) throw GradleException(out.toString().trim())
        }
    }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(latasCheckHexagonPlugin) }
