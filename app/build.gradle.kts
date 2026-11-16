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

fun registerNativeSubproject(prefix: String, subprojectDir: String, soFileName: String) {
    val nativeBuildDir = File(buildDir, "latas_native/$prefix/$latasAbi")

    val configure = tasks.register<Exec>("latas${prefix}Configure") {
        group = "latas"
        description = "Configure the $subprojectDir CMake subproject"
        outputs.file(File(nativeBuildDir, "build.ninja"))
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
            "-DCMAKE_BUILD_TYPE=Release"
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

registerNativeSubproject("Llama", "llama_subproject", "liblatas_llama.so")
registerNativeSubproject("Whisper", "whisper_subproject", "liblatas_whisper.so")
registerNativeSubproject("Sd", "sd_subproject", "liblatas_sd.so")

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
        versionCode = 5
        versionName = "5.0"

        ndk {
            abiFilters.add("arm64-v8a")
        }
    }

    sourceSets {
        named("main") {
            jniLibs.srcDir(latasJniLibsRoot)
            assets.srcDir(latasAssetsRoot)
        }
    }

    androidResources {
        // Keep the Whisper model uncompressed: faster first-run extraction and
        // lets the app read its size with AssetManager.openFd().
        noCompress += "bin"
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
    dependsOn("latasLlamaPackage", "latasWhisperPackage", "latasSdPackage", latasDownloadWhisper)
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
