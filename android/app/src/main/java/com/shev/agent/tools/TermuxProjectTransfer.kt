package com.shev.agent.tools

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Validates a generated project in MegaAgent's private sandbox, zips only approved
 * text files, and transfers the archive to Termux over a one-shot loopback HTTP server.
 */
internal class TermuxProjectTransfer(private val context: Context) {
    suspend fun transfer(projectId: String): TermuxBuildResult {
        if (!TermuxBuildCommandPolicy.isValidProjectId(projectId)) {
            return TermuxBuildResult(-1, "", "", "Недопустимый ID проекта.")
        }
        val sandboxRoot = File(context.filesDir, "megaagent-sandbox").canonicalFile
        val projectsDirectory = File(sandboxRoot, "projects")
        val projectCandidate = File(projectsDirectory, projectId)
        if (Files.isSymbolicLink(projectsDirectory.toPath()) || Files.isSymbolicLink(projectCandidate.toPath())) {
            return TermuxBuildResult(-1, "", "", "Каталог проекта содержит символическую ссылку; передача отклонена.")
        }
        val projectRoot = projectCandidate.canonicalFile
        if (!projectRoot.path.startsWith(sandboxRoot.path + File.separator) || !projectRoot.isDirectory) {
            return TermuxBuildResult(-1, "", "", "Проект не найден в приватной песочнице MegaAgent: projects/" + projectId)
        }

        val fileMap = linkedMapOf<String, String>()
        try {
            val entries = projectRoot.walkTopDown().take(MAX_PROJECT_ENTRIES + 1).toList()
            if (entries.size > MAX_PROJECT_ENTRIES) {
                return TermuxBuildResult(-1, "", "", "В проекте слишком много файлов и каталогов.")
            }
            if (entries.any { Files.isSymbolicLink(it.toPath()) }) {
                return TermuxBuildResult(-1, "", "", "Проект содержит символическую ссылку; передача отклонена.")
            }
            var totalBytes = 0L
            var fileCount = 0
            for (file in entries.filter { it.isFile }) {
                fileCount++
                if (fileCount > GeneratedProjectBuildPolicy.MAX_FILES) {
                    return TermuxBuildResult(-1, "", "", "В проекте превышен лимит файлов.")
                }
                if (file.length() > GeneratedProjectBuildPolicy.MAX_FILE_BYTES) {
                    return TermuxBuildResult(-1, "", "", "Файл превышает лимит размера: " + file.name)
                }
                totalBytes += file.length()
                if (totalBytes > GeneratedProjectBuildPolicy.MAX_TOTAL_BYTES) {
                    return TermuxBuildResult(-1, "", "", "Проект превышает общий лимит размера.")
                }
                val canonical = file.canonicalFile
                if (!canonical.path.startsWith(projectRoot.path + File.separator)) {
                    return TermuxBuildResult(-1, "", "", "Файл выходит за пределы каталога проекта.")
                }
                val relative = projectRoot.toPath().relativize(file.toPath()).toString()
                    .replace(File.separatorChar, '/')
                if (!GeneratedProjectBuildPolicy.isSafeRelativePath(relative)) {
                    return TermuxBuildResult(-1, "", "", "Недопустимый файл проекта: " + relative)
                }
                val bytes = file.readBytes()
                val text = String(bytes, StandardCharsets.UTF_8)
                if (!text.toByteArray(StandardCharsets.UTF_8).contentEquals(bytes)) {
                    return TermuxBuildResult(-1, "", "", "Файл не является корректным UTF-8 текстом: " + relative)
                }
                fileMap[relative] = text
            }
        } catch (failure: Exception) {
            return TermuxBuildResult(-1, "", "", "Не удалось прочитать проект: " + (failure.message ?: "ошибка"))
        }

        val validation = GeneratedProjectBuildPolicy.validate(projectId, fileMap)
        if (!validation.accepted) {
            return TermuxBuildResult(-1, "", "", "Проверка проекта отклонена: " + (validation.reason ?: "неизвестная ошибка"))
        }

        val archiveDir = File(context.cacheDir, "megaagent-project-transfer").apply { mkdirs() }
        val archive = File(archiveDir, projectId + "-" + UUID.randomUUID() + ".zip")
        try {
            ZipOutputStream(archive.outputStream().buffered()).use { zip ->
                for ((path, text) in fileMap) {
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(text.toByteArray(StandardCharsets.UTF_8))
                    zip.closeEntry()
                }
            }
            return serveArchiveToTermux(projectId, archive)
        } catch (failure: Exception) {
            return TermuxBuildResult(-1, "", "", "Передача проекта не выполнена: " + (failure.message ?: "ошибка"))
        } finally {
            archive.delete()
        }
    }

    private suspend fun serveArchiveToTermux(projectId: String, archive: File): TermuxBuildResult = coroutineScope {
        val token = UUID.randomUUID().toString().replace("-", "")
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply {
            soTimeout = TRANSFER_TIMEOUT_MS.toInt()
        }
        val port = server.localPort
        val serverTask = async(Dispatchers.IO) {
            serveSingleDownload(server, archive, token)
        }
        try {
            val zipPath = "\$HOME/.megaagent/tmp/" + projectId + ".zip"
            val targetPath = "\$HOME/megaagent-projects/" + projectId
            val stagingPath = "\$HOME/megaagent-projects/" + projectId + ".staging"
            val command = "set -e; mkdir -p \"\$HOME/.megaagent/tmp\" \"\$HOME/megaagent-projects\"; " +
                "curl -fsS --max-time 180 'http://127.0.0.1:" + port + "/" + token + "' -o \"" + zipPath + "\"; " +
                "unzip -tq \"" + zipPath + "\" >/dev/null; rm -rf \"" + stagingPath + "\"; mkdir -p \"" + stagingPath + "\"; " +
                "unzip -oq \"" + zipPath + "\" -d \"" + stagingPath + "\"; " +
                "if [ -d \"" + targetPath + "\" ]; then mv \"" + targetPath + "\" \"" + targetPath + ".backup-$(date +%s)\"; fi; " +
                "mv \"" + stagingPath + "\" \"" + targetPath + "\"; rm -f \"" + zipPath + "\"; echo PROJECT_TRANSFER_OK"
            val result = TermuxBuildBridge.execute(
                context,
                TermuxBuildCommandPolicy.Command.Shell(command),
                timeoutMs = TRANSFER_TIMEOUT_MS
            )
            if (result.succeeded) withTimeout(TRANSFER_TIMEOUT_MS) { serverTask.await() }
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            TermuxBuildResult(-1, "", "", "Ошибка локальной передачи проекта: " + (failure.message ?: "ошибка"))
        } finally {
            runCatching { server.close() }
            serverTask.cancel()
        }
    }

    private fun serveSingleDownload(server: ServerSocket, archive: File, token: String) {
        server.accept().use { socket ->
            socket.soTimeout = TRANSFER_TIMEOUT_MS.toInt()
            val input = socket.getInputStream()
            val requestLine = readHttpLine(input)
            var headerBytes = 0
            while (true) {
                val line = readHttpLine(input)
                if (line.isEmpty()) break
                headerBytes += line.length
                if (headerBytes > MAX_HTTP_HEADER_BYTES) throw IllegalArgumentException("HTTP headers too large")
            }
            val output = socket.getOutputStream().buffered()
            val validRequest = requestLine == "GET /" + token + " HTTP/1.1" ||
                requestLine == "GET /" + token + " HTTP/1.0"
            if (!validRequest) {
                output.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                output.flush()
                return
            }
            val headers = "HTTP/1.1 200 OK\r\nContent-Type: application/zip\r\nContent-Length: " +
                archive.length() + "\r\nConnection: close\r\n\r\n"
            output.write(headers.toByteArray(StandardCharsets.US_ASCII))
            archive.inputStream().buffered().use { it.copyTo(output) }
            output.flush()
        }
    }

    private fun readHttpLine(input: InputStream): String {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value < 0 || value == '\n'.code) break
            if (value != '\r'.code) bytes.write(value)
            if (bytes.size() > MAX_HTTP_HEADER_BYTES) throw IllegalArgumentException("HTTP line too long")
        }
        return bytes.toString(StandardCharsets.US_ASCII.name())
    }

    private companion object {
        const val TRANSFER_TIMEOUT_MS = 180_000L
        const val MAX_HTTP_HEADER_BYTES = 16_384
        const val MAX_PROJECT_ENTRIES = 512
    }
}
