package com.infinitecloner.manager

import android.content.Context
import java.io.File

internal object StubTemplateExtractor {
    private const val ASSET_NAME = "stub_template.apk"

    fun extractToPrivateStorage(context: Context): File {
        val dir = File(context.filesDir, "template").apply { mkdirs() }
        val targetFile = File(dir, ASSET_NAME)
        val tempFile = File(dir, "$ASSET_NAME.tmp")
        context.assets.open(ASSET_NAME).use { input ->
            tempFile.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        if (targetFile.exists()) targetFile.delete()
        check(tempFile.renameTo(targetFile)) { "Failed extracting $ASSET_NAME" }
        return targetFile
    }
}
