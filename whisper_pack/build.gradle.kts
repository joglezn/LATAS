// Play Asset Delivery pack with the Whisper voice model, delivered at install time (it keeps the base module under Play's 200 MB limit).
// Only used by the Play bundle: ./gradlew :app:bundleRelease -Platas.edition=play -Platas.playPad=true  (see BUILDING.md).
plugins {
    id("com.android.asset-pack")
}

assetPack {
    packName.set("whisper")
    dynamicDelivery {
        deliveryType.set("install-time")
    }
}

// The model is downloaded by the app module (cached in .latas-cache/) and copied here before anything in this module runs.
val latasWhisperPackAssets = tasks.register<Copy>("latasWhisperPackAssets") {
    dependsOn(":app:latasDownloadWhisper")
    from(File(rootDir, ".latas-cache/assets"))
    into(File(projectDir, "src/main/assets"))
}
tasks.configureEach {
    if (name != "latasWhisperPackAssets") dependsOn(latasWhisperPackAssets)
}
