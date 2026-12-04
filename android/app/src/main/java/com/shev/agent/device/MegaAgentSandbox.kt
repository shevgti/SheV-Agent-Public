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
            "replace_file" -> {
                require(content.toByteArray(StandardCharsets.UTF_8).size <= MAX_BYTES) {
                    "Текст превышает лимит 512 КиБ."
                }
                val file = resolve(path)
                check(file.isFile) { "Файл для замены не найден; сначала создай его через write_file." }
                val temp = File(file.parentFile, file.name + ".megaagent-tmp-" + java.util.UUID.randomUUID())
                try {
                    temp.outputStream().buffered().use { it.write(content.toByteArray(StandardCharsets.UTF_8)) }
                    val staged = temp.inputStream().bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                    check(staged == content) { "Проверка временного файла не совпала с исходным текстом." }
                    try {
                        java.nio.file.Files.move(
                            temp.toPath(), file.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE
                        )
                    } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                        java.nio.file.Files.move(
                            temp.toPath(), file.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING
                        )
                    }
                    val readBack = file.inputStream().bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                    check(readBack == content) { "Проверка чтения после замены не совпала с исходным текстом." }
                    "replaced=true\nread_back_verified=true\npath=" + file.absolutePath + "\nbytes=" + file.length()
                } catch (failure: Exception) {
                    temp.delete()
                    throw failure
                }
            }
            else -> throw IllegalArgumentException("Разрешены только команды pwd, list, read_file, write_file, replace_file. Произвольный shell-код не выполняется.")
        }
    }

    private fun resolve(relativePath: String): File {
        require(relativePath.isNotBlank()) { "Укажи относительный путь внутри песочницы." }
        val requested = File(relativePath)
        require(!requested.isAbsolute) { "Абсолютные пути запрещены в песочнице." }
        val unresolved = File(root, relativePath)
        var parent = root
        relativePath.split(File.separatorChar).dropLast(1).forEach { segment ->
            parent = File(parent, segment)
            require(!java.nio.file.Files.isSymbolicLink(parent.toPath())) {
                "Символические ссылки в путях песочницы запрещены."
            }
        }
        require(!java.nio.file.Files.isSymbolicLink(unresolved.toPath())) {
            "Символические ссылки в путях песочницы запрещены."
        }
        val resolved = unresolved.canonicalFile
        require(resolved.path.startsWith(root.path + File.separator)) {
            "Отказано: путь выходит за пределы песочницы."
        }
        return resolved
    }

    private companion object {
        const val MAX_BYTES = 512 * 1024
    }
}
