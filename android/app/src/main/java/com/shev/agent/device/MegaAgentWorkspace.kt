package com.shev.agent.device

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.webkit.MimeTypeMap
import android.provider.DocumentsContract
import java.io.ByteArrayOutputStream

/** SAF-only workspace access. All operations stay inside the tree explicitly selected by the owner. */
object MegaAgentWorkspace {
    data class Entry(val name: String, val uri: String, val isDirectory: Boolean, val mimeType: String)

    private const val PREFS = "megaagent_device_bridge"
    private const val TREE_KEY = "workspace_tree_uri"
    private const val MAX_READ_BYTES = 512 * 1024

    private fun selectedTree(context: Context): Uri =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(TREE_KEY, null)
            ?.let(Uri::parse)
            ?: throw IllegalStateException("Сначала выбери рабочую папку: меню чата → «Папка проекта».")

    fun list(context: Context): List<Entry> {
        val savedTree = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(TREE_KEY, null)
        if (savedTree.isNullOrBlank()) {
            check(Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()) {
                "Сначала выбери рабочую папку или включи «Доступ ко всем файлам» в настройках MegaAgent."
            }
            val root = Environment.getExternalStorageDirectory()
            return root.listFiles().orEmpty()
                .sortedBy { it.name.lowercase() }
                .take(200)
                .map { file ->
                    val extension = file.extension.lowercase()
                    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
                        ?: if (file.isDirectory) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream"
                    Entry(file.name, Uri.fromFile(file).toString(), file.isDirectory, mime)
                }
        }
        val tree = Uri.parse(savedTree)
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, rootId)
        val result = ArrayList<Entry>()
        context.contentResolver.query(
            children,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            ),
            null, null,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME + " ASC"
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext() && result.size < 200) {
                val id = cursor.getString(idColumn) ?: continue
                val name = cursor.getString(nameColumn).orEmpty()
                val mime = cursor.getString(mimeColumn).orEmpty()
                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                result += Entry(name, uri.toString(), mime == DocumentsContract.Document.MIME_TYPE_DIR, mime)
            }
        }
        return result
    }


    /** Creates a new UTF-8 text file in the owner-selected SAF root; never overwrites an existing file. */
    fun createTextFile(context: Context, requestedName: String, content: String): Entry {
        require(content.toByteArray(Charsets.UTF_8).size <= MAX_READ_BYTES) {
            "Текст превышает лимит 512 КиБ."
        }
        val name = requestedName.trim()
        require(name.isNotBlank() && name.length <= 120 && name !in setOf(".", "..")) {
            "Имя файла должно содержать от 1 до 120 символов."
        }
        require(name.none { it == '/' || it == 92.toChar() || it == 0.toChar() }) {
            "Имя файла не должно содержать разделители пути."
        }
        val tree = selectedTree(context)
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
        val created = DocumentsContract.createDocument(
            context.contentResolver, root, "text/plain", name
        ) ?: throw IllegalStateException("Провайдер SAF не создал файл.")
        try {
            context.contentResolver.openOutputStream(created, "w")?.use { output ->
                output.write(content.toByteArray(Charsets.UTF_8))
                output.flush()
            } ?: throw IllegalStateException("Не удалось открыть новый файл для записи.")
            val verified = read(context, created.toString())
            require(verified == content) { "Проверка записи не пройдена: содержимое отличается." }
            return Entry(name, created.toString(), false, "text/plain")
        } catch (failure: Exception) {
            // The file is deliberately retained for user inspection if verification fails.
            throw IllegalStateException(
                "Файл создан, но запись/проверка не завершилась успешно: ${failure.message ?: "ошибка"}. URI: $created",
                failure
            )
        }
    }

    fun read(context: Context, documentUri: String): String {
        val uri = Uri.parse(documentUri)
        if (uri.scheme == "file") {
            check(Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()) {
                "Для чтения файлов требуется разрешение «Доступ ко всем файлам»."
            }
            val root = Environment.getExternalStorageDirectory().canonicalFile
            val file = java.io.File(uri.path ?: error("Пустой путь файла.")).canonicalFile
            require(file.path.startsWith(root.path + java.io.File.separator)) {
                "Отказано: путь находится за пределами общего хранилища Android."
            }
            require(file.isFile) { "Указанный путь не является файлом." }
            require(file.length() <= MAX_READ_BYTES) { "Файл превышает лимит чтения 512 КиБ." }
            return file.inputStream().bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
        require(uri.scheme == "content") { "Ожидается URI документа из выбранной рабочей папки." }
        val tree = selectedTree(context)
        require(DocumentsContract.isDocumentUri(context, uri)) { "URI не является документом SAF." }
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val uriTreeId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        require(uri.authority == tree.authority && uriTreeId == rootId) {
            "Отказано: файл находится за пределами выбранной рабочей папки."
        }
        val mime = context.contentResolver.getType(uri).orEmpty()
        require(mime != DocumentsContract.Document.MIME_TYPE_DIR) { "Нельзя читать каталог как файл." }
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Не удалось открыть выбранный файл.")
        input.use { stream ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                total += count
                require(total <= MAX_READ_BYTES) { "Файл превышает лимит чтения 512 КиБ." }
                output.write(buffer, 0, count)
            }
            return output.toString(Charsets.UTF_8.name())
        }
    }
}
