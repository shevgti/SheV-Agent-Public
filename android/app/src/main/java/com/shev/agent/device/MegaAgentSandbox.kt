package com.shev.agent.device

import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Small app-private file sandbox for diagnostics and scratch work.
 *
 * It is not a general-purpose process/container sandbox: it never launches a shell or
 * executes user-supplied code. Every path is canonicalized and confined to one private root.
 */
internal class MegaAgentSandbox(rootDirectory: File) {
    private val root: File = rootDirectory.canonicalFile

    init {
        check(root.isDirectory || root.mkdirs()) { "Не удалось создать приватную папку песочницы." }
    }

    fun execute(command: String, path: String = "", content: String = ""): String {
        return when (command.trim().lowercase()) {
            "pwd" -> root.absolutePath
            "list" -> {
                val directory = if (path.isBlank()) root else resolve(path)
                require(directory.isDirectory) { "В песочнице нет такого каталога." }
                directory.listFiles().orEmpty()
                    .sortedBy { it.name.lowercase() }
                    .joinToString("\n") { if (it.isDirectory) "[DIR] ${it.name}" else "[FILE] ${it.name}" }
                    .ifBlank { "Песочница пуста." }
            }
            "read_file" -> {
                val file = resolve(path)
                require(file.isFile) { "Файл песочницы не найден." }
                require(file.length() <= MAX_BYTES) { "Файл превышает лимит 512 КиБ." }
                "path=${file.absolutePath}\ncontent=" +
                    file.inputStream().bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            }
            "write_file" -> {
                require(content.toByteArray(StandardCharsets.UTF_8).size <= MAX_BYTES) {
                    "Текст превышает лимит 512 КиБ."
                }
                val file = resolve(path)
                check(file.parentFile?.isDirectory == true || file.parentFile?.mkdirs() == true) {
                    "Не удалось создать каталог внутри песочницы."
                }
                check(file.createNewFile()) { "Файл уже существует; перезапись запрещена." }
                try {
                    file.outputStream().buffered().use { it.write(content.toByteArray(StandardCharsets.UTF_8)) }
                    val readBack = file.inputStream().bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                    check(readBack == content) { "Проверка чтения после записи не совпала с исходным текстом." }
                    "created=true\nread_back_verified=true\npath=${file.absolutePath}\nbytes=${file.length()}"
                } catch (failure: Exception) {
                    file.delete()
                    throw failure
                }
            }
            else -> throw IllegalArgumentException("Разрешены только команды pwd, list, read_file, write_file. Произвольный shell-код не выполняется.")
        }
    }

    private fun resolve(relativePath: String): File {
        require(relativePath.isNotBlank()) { "Укажи относительный путь внутри песочницы." }
        val requested = File(relativePath)
        require(!requested.isAbsolute) { "Абсолютные пути запрещены в песочнице." }
        val resolved = File(root, relativePath).canonicalFile
        require(resolved.path.startsWith(root.path + File.separator)) {
            "Отказано: путь выходит за пределы песочницы."
        }
        return resolved
    }

    private companion object {
        const val MAX_BYTES = 512 * 1024
    }
}
