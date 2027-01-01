// Play Asset Delivery pack with the TinyASR voice models, delivered at install time (it keeps the base module under Play's 200 MB limit).
// Only used by the Play bundle: ./gradlew :app:bundleRelease -Platas.edition=play -Platas.playPad=true  (see BUILDING.md).
plugins {
    id("com.android.asset-pack")
}

assetPack {
    packName.set("voice")
    dynamicDelivery {
        deliveryType.set("install-time")
    }
}

// The models are downloaded by the app module (cached in .latas-cache/) and copied here before anything in this module runs.
val latasVoicePackAssets = tasks.register<Copy>("latasVoicePackAssets") {
    dependsOn(":app:latasDownloadTinyasr")
    from(File(rootDir, ".latas-cache/assets")) { include("tinyasr/**") }
    into(File(projectDir, "src/main/assets"))
}
tasks.configureEach {
    if (name != "latasVoicePackAssets") dependsOn(latasVoicePackAssets)
}
