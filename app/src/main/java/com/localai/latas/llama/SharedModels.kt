// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.llama

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import com.localai.latas.BuildConfig
import java.io.File

/**
 * Test builds only (`-Platas.appIdSuffix`): the models are kept in `Downloads/LATAS/models`, so several test builds
 * (and re-installs) share them instead of downloading each model again. It needs "all files access", which a store build
 * never asks for ([BuildConfig.SHARED_MODELS] is false there and every function here does nothing).
 */
object SharedModels {
    /** True when this is a test build that should use the shared folder. */
    val enabled: Boolean get() = BuildConfig.SHARED_MODELS

    fun granted(): Boolean = enabled && Environment.isExternalStorageManager()

    /** `Downloads/LATAS/models`, created if needed; null when not enabled or the access was not granted. */
    fun dir(): File? {
        if (!granted()) return null
        val d = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "LATAS/models")
        return if (d.isDirectory || d.mkdirs()) d else null
    }

    /** Folders to look for models in: the shared one first, then the app's own. */
    fun searchDirs(context: Context): List<File> =
        listOfNotNull(dir(), context.getExternalFilesDir(null)?.let { File(it, "models") }).distinct()

    /** Opens the system screen where the user allows all-files access for this app. */
    fun requestIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + context.packageName))
}
