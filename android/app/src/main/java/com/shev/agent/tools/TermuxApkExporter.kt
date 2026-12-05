package com.shev.agent.tools

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

internal data class TermuxApkExportResult(
    val uri: Uri,
    val displayPath: String
)

/**
 * Copies a verified APK into the user's public Downloads folder so the artifact
 * is available outside MegaAgent's private app storage.
 */
internal object TermuxApkExporter {
    fun export(context: Context, apk: File, projectId: String): TermuxApkExportResult {
        require(TermuxBuildCommandPolicy.isValidProjectId(projectId)) {
            "Недопустимый ID проекта для экспорта APK."
        }
        require(apk.isFile && apk.length() > 0L) {
            "Проверенный APK не найден в приватном хранилище MegaAgent."
        }

        val displayName = "MegaAgent-$projectId.apk"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/vnd.android.package-archive")
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + File.separator + "MegaAgent"
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Android не создал APK в папке Загрузки.")
            try {
                resolver.openOutputStream(uri, "w")?.use { output ->
                    apk.inputStream().buffered().use { input -> input.copyTo(output) }
                    output.flush()
                } ?: throw IllegalStateException("Не удалось записать APK в папку Загрузки.")
                val ready = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                check(resolver.update(uri, ready, null, null) == 1) {
                    "APK скопирован, но Android не завершил публикацию файла."
                }
                return TermuxApkExportResult(uri, "Загрузки/MegaAgent/$displayName")
            } catch (failure: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw failure
            }
        }

        val downloads = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: throw IllegalStateException("Внешняя папка загрузок приложения недоступна.")
        val directory = File(downloads, "MegaAgent")
        check(directory.exists() || directory.mkdirs()) {
            "Не удалось создать папку Загрузки/MegaAgent."
        }
        val destination = File(directory, displayName)
        val temporary = File(directory, "$displayName.part")
        try {
            apk.inputStream().buffered().use { input ->
                temporary.outputStream().buffered().use { output -> input.copyTo(output) }
            }
            check(temporary.length() == apk.length()) { "Проверка размера APK после копирования не пройдена." }
            check(temporary.renameTo(destination)) { "Не удалось опубликовать APK в папке Загрузки." }
            return TermuxApkExportResult(Uri.fromFile(destination), "Папка загрузок MegaAgent: ${destination.absolutePath}")
        } catch (failure: Exception) {
            temporary.delete()
            throw failure
        }
    }
}
