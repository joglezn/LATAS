import java.net.HttpURLConnection
import java.net.URL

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

// Qualcomm AI Runtime SDK (QAIRT) for NPU image generation. Optional: set
// latas.qnnSdk=/path/to/qairt/2.51.0.260929 in gradle.properties (or -P, or the
// QNN_SDK_ROOT environment variable). Without it the app builds and runs as before,
// just without the NPU option. See README "Image generation on the NPU".
val latasQnnSdk: File? = ((findProperty("latas.qnnSdk") as String?) ?: System.getenv("QNN_SDK_ROOT"))
    ?.takeIf { it.isNotBlank() }
    ?.let { File(it) }
    ?.takeIf { File(it, "include/QNN/QnnInterface.h").exists() }
// Qualcomm Hexagon SDK (6.4+) for the text model's NPU backend (llama.cpp ggml-hexagon).
// Optional: latas.hexagonSdk=/path/to/Hexagon_SDK/6.7.0.0 (or -P, or HEXAGON_SDK_ROOT).
// Its Hexagon compiler builds the NPU kernels and runs on Linux x86-64 (or WSL / a container).
val latasHexagonSdk: File? = ((findProperty("latas.hexagonSdk") as String?) ?: System.getenv("HEXAGON_SDK_ROOT"))
    ?.takeIf { it.isNotBlank() }
    ?.let { File(it) }
    ?.takeIf { File(it, "hexagon_sdk.json").exists() }
// Hexagon generations with published SD 1.5 NPU models: 8 Gen 2, 8 Gen 3, 8 Elite, 8 Elite Gen 5.
val latasHexagonArchs = listOf(73, 75, 79, 81)

fun registerNativeSubproject(prefix: String, subprojectDir: String, soFileName: String, extraArgs: List<String> = emptyList()) {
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
        into(File(latasJniLibsRoot, latasAbi))
    }
}

registerNativeSubproject(
    "Llama", "llama_subproject", "liblatas_llama.so",
    listOf("-DHEXAGON_SDK_ROOT=${latasHexagonSdk?.absolutePath ?: ""}")
)

// NPU-side kernels of llama.cpp's Hexagon backend (llama.cpp code, MIT), built for each
// Hexagon generation; FastRPC loads them from the app's native library directory.
val latasHtpKernels = tasks.register<Copy>("latasHtpKernels") {
    group = "latas"
    description = "Copy llama.cpp's Hexagon NPU kernels (libggml-htp-v*.so) into the APK"
    dependsOn("latasLlamaBuild")
    into(File(latasJniLibsRoot, latasAbi))
    if (latasHexagonSdk != null) {
        from(File(buildDir, "latas_native/Llama/$latasAbi/llama_local_bin/ggml/src/ggml-hexagon")) {
            include("libggml-htp-v*.so")
        }
    }
}
registerNativeSubproject("Whisper", "whisper_subproject", "liblatas_whisper.so")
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
    rename { "NOTICE.txt" }
    into(File(latasNoticeAssetsRoot, "licenses"))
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
    compileSdk = 34

    defaultConfig {
        applicationId = "com.localai.latas"
        minSdk = 28
        targetSdk = 34
        versionCode = 6
        versionName = "6.0.0-beta.1"

        ndk {
            abiFilters.add("arm64-v8a")
        }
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
            val hasKey = !((findProperty("latas.keystore") as String?) ?: System.getenv("LATAS_KEYSTORE")).isNullOrBlank()
            if (hasKey) signingConfig = signingConfigs.getByName("release")
        }
    }

    sourceSets {
        named("main") {
            jniLibs.srcDir(latasJniLibsRoot)
            assets.srcDir(latasAssetsRoot)
            assets.srcDir(latasQnnAssetsRoot)
            assets.srcDir(latasNoticeAssetsRoot)
        }
    }

    androidResources {
        // Keep the Whisper model uncompressed: faster first-run extraction and
        // lets the app read its size with AssetManager.openFd().
        noCompress += "bin"
    }

    packaging {
        jniLibs {
            // Installed as real files: the NPU (DSP) loads libQnnHtpV*Skel.so from the
            // app's native library directory through ADSP_LIBRARY_PATH.
            useLegacyPackaging = true
            // Qualcomm's binaries (the Skel ones are Hexagon code) must not be stripped.
            keepDebugSymbols += listOf("**/libQnnHtp*.so", "**/libQnnSystem.so", "**/libggml-htp-*.so")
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
    dependsOn("latasLlamaPackage", "latasWhisperPackage", "latasSdPackage", latasQnnLibs, latasQnnNotices, latasNoticeAsset, latasHtpKernels, latasDownloadWhisper)
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.6.2")
    implementation("com.google.android.material:material:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    val roomVersion = "2.6.1"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")
}
