package com.shev.agent.tools

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

internal data class TermuxApkImportResult(
    val file: File? = null,
    val packageName: String? = null,
    val sha256: String? = null,
    val error: String? = null
) {
    val succeeded: Boolean get() = file != null && packageName != null && sha256 != null && error == null
}

/** Receives a verified APK from Termux over a one-shot authenticated loopback HTTP POST. */
internal class TermuxApkTransfer(private val context: Context) {
    suspend fun receive(projectId: String, expectedSha256: String): TermuxApkImportResult {
        if (!TermuxBuildCommandPolicy.isValidProjectId(projectId) ||
            !expectedSha256.matches(Regex("[a-fA-F0-9]{64}"))
        ) {
            return TermuxApkImportResult(error = "Недопустимый ID проекта или SHA-256.")
        }

        val outputDirectory = File(context.filesDir, "megaagent-artifacts/" + projectId).canonicalFile
        val artifactRoot = File(context.filesDir, "megaagent-artifacts").canonicalFile
        if (!outputDirectory.path.startsWith(artifactRoot.path + File.separator)) {
            return TermuxApkImportResult(error = "Путь APK выходит за пределы хранилища артефактов.")
        }
        if (!outputDirectory.exists() && !outputDirectory.mkdirs()) {
            return TermuxApkImportResult(error = "Не удалось создать папку для APK.")
        }

        val destination = File(outputDirectory, "app-debug.apk")
        val temporary = File(outputDirectory, "app-debug.apk.part")
        val token = UUID.randomUUID().toString().replace("-", "")
        val server = try {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply {
                soTimeout = TRANSFER_TIMEOUT_MS.toInt()
            }
        } catch (failure: Exception) {
            return TermuxApkImportResult(error = "Не удалось открыть локальный канал передачи APK: " + (failure.message ?: "ошибка"))
        }

        return coroutineScope {
            val serverTask = async(Dispatchers.IO) {
                receiveOneUpload(server, token, temporary, expectedSha256.lowercase())
            }
            try {
                val apkPath = "\$HOME/megaagent-builds/" + projectId + "/app-debug.apk"
                val command = "curl -fsS --max-time 180 -H 'Expect:' -X POST --data-binary @\"" + apkPath +
                    "\" 'http://127.0.0.1:" + server.localPort + "/" + token + "'"
                val transfer = TermuxBuildBridge.execute(
                    context,
                    TermuxBuildCommandPolicy.Command.Shell(command),
                    timeoutMs = TRANSFER_TIMEOUT_MS
                )
                if (!transfer.succeeded) {
                    return@coroutineScope TermuxApkImportResult(
                        error = transfer.hostError ?: transfer.stderr.ifBlank { transfer.stdout }
                    )
                }
                val received = withTimeout(TRANSFER_TIMEOUT_MS) { serverTask.await() }
                if (received.error != null || received.sha256 == null) {
                    return@coroutineScope TermuxApkImportResult(error = received.error ?: "APK не был принят.")
                }
                try {
                    Files.move(
                        temporary.toPath(), destination.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }

                val packageInfo = context.packageManager.getPackageArchiveInfo(destination.absolutePath, 0)
                val packageName = packageInfo?.packageName
                if (packageName.isNullOrBlank()) {
                    destination.delete()
                    return@coroutineScope TermuxApkImportResult(error = "APK передан, но Android не смог прочитать package metadata.")
                }
                TermuxApkImportResult(destination, packageName, received.sha256)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                temporary.delete()
                TermuxApkImportResult(error = "Не удалось получить APK: " + (failure.message ?: "ошибка"))
            } finally {
                runCatching { server.close() }
                serverTask.cancel()
                if (temporary.exists()) temporary.delete()
            }
        }
    }

    private fun receiveOneUpload(
        server: ServerSocket,
        token: String,
        temporary: File,
        expectedSha256: String
    ): UploadResult {
        server.accept().use { socket ->
            socket.soTimeout = TRANSFER_TIMEOUT_MS.toInt()
            val input = socket.getInputStream()
            val requestLine = readHttpLine(input)
            val headers = linkedMapOf<String, String>()
            var headerBytes = 0
            while (true) {
                val line = readHttpLine(input)
                if (line.isEmpty()) break
                headerBytes += line.length
                if (headerBytes > MAX_HTTP_HEADER_BYTES) throw IllegalArgumentException("HTTP headers too large")
                val separator = line.indexOf(':')
                if (separator > 0) headers[line.substring(0, separator).trim().lowercase()] =
                    line.substring(separator + 1).trim()
            }

            val validRequest = requestLine == "POST /" + token + " HTTP/1.1" ||
                requestLine == "POST /" + token + " HTTP/1.0"
            val length = headers["content-length"]?.toLongOrNull()
            if (!validRequest || headers.containsKey("transfer-encoding") ||
                length == null || length !in 1..MAX_APK_BYTES
            ) {
                writeResponse(socket.getOutputStream(), 400, "Invalid upload request")
                return UploadResult(error = "Termux прислал некорректный запрос APK.")
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var remaining = length
            FileOutputStream(temporary).use { fileOutput ->
                val buffer = ByteArray(32 * 1024)
                while (remaining > 0) {
                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (count < 0) throw IllegalStateException("APK upload ended before Content-Length bytes arrived.")
                    fileOutput.write(buffer, 0, count)
                    digest.update(buffer, 0, count)
                    remaining -= count
                }
                fileOutput.fd.sync()
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            if (actualSha != expectedSha256) {
                temporary.delete()
                writeResponse(socket.getOutputStream(), 422, "SHA-256 mismatch")
                return UploadResult(error = "SHA-256 APK не совпал с результатом проверенной сборки.")
            }
            writeResponse(socket.getOutputStream(), 200, "APK_RECEIVED")
            return UploadResult(sha256 = actualSha)
        }
    }

    private fun writeResponse(output: java.io.OutputStream, status: Int, message: String) {
        val body = message.toByteArray(StandardCharsets.UTF_8)
        val reason = if (status == 200) "OK" else if (status == 422) "Unprocessable Entity" else "Bad Request"
        val headers = "HTTP/1.1 " + status + " " + reason +
            "\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: " + body.size +
            "\r\nConnection: close\r\n\r\n"
        output.write(headers.toByteArray(StandardCharsets.US_ASCII))
        output.write(body)
        output.flush()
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

    private data class UploadResult(val sha256: String? = null, val error: String? = null)

    private companion object {
        const val TRANSFER_TIMEOUT_MS = 180_000L
        const val MAX_HTTP_HEADER_BYTES = 16_384
        const val MAX_APK_BYTES = 200L * 1024 * 1024
    }
}
