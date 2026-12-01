package com.shev.agent.model

import android.content.Context
import android.os.Build
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Secure, resumable installer for the pinned Bonsai GGUF; native ARM64 runtime is APK-bundled. */
class BonsaiInstallManager(context: Context) {
    private val appContext = context.applicationContext
    private val root = File(appContext.filesDir, "bonsai")
    private val model = File(root, MODEL_FILE)
    private val modelPart = File(root, "$MODEL_FILE.part")
    private val modelMarker = File(root, "model.sha256")

    data class Progress(val stage: String, val downloaded: Long, val total: Long?) {
        val fraction: Float? get() = total?.takeIf { it > 0L }?.let {
            (downloaded.toDouble() / it).toFloat().coerceIn(0f, 1f)
        }
    }

    fun installedModelFile(): File = model
    fun installedRuntimeLibDirectory(): File = File(appContext.applicationInfo.nativeLibraryDir)

    suspend fun isModelInstalled() = withContext(Dispatchers.IO) {
        model.isFile && model.length() in MIN_MODEL_BYTES..MAX_MODEL_BYTES &&
            modelMarker.isFile && modelMarker.readText().trim() == MODEL_SHA256
    }

    suspend fun isRuntimeInstalled() = withContext(Dispatchers.IO) {
        val abi = Build.SUPPORTED_ABIS.firstOrNull { it in SUPPORTED_RUNTIME_ABIS }
            ?: return@withContext false
        val requiredLibraries = CORE_RUNTIME_LIBRARIES +
            if (abi == "arm64-v8a") OPENCL_RUNTIME_LIBRARIES else emptyList()
        requiredLibraries.all { File(installedRuntimeLibDirectory(), it).isFile }
    }

    suspend fun installModel(onProgress: (Progress) -> Unit = {}): File = withContext(Dispatchers.IO) {
        root.mkdirs()
        if (isModelInstalled()) return@withContext model
        requireFreeSpace(MAX_MODEL_BYTES + STORAGE_RESERVE_BYTES)
        download(MODEL_URL, modelPart, MAX_MODEL_BYTES, "Модель", onProgress)
        if (modelPart.length() !in MIN_MODEL_BYTES..MAX_MODEL_BYTES) {
            modelPart.delete()
            error("Размер GGUF не соответствует ожидаемому; неполный файл удалён.")
        }
        if (sha256(modelPart) != MODEL_SHA256) {
            modelPart.delete()
            error("SHA-256 Bonsai не совпал; файл удалён, повтори загрузку.")
        }
        promote(modelPart, model)
        modelMarker.writeText(MODEL_SHA256)
        // Keep the previous 9B file until the new 4B model is fully downloaded and
        // hash-verified; only then reclaim its storage. The new model is now authoritative.
        File(root, "Ternary-Bonsai-2-9B-Q2_0.gguf").delete()
        File(root, "Ternary-Bonsai-2-9B-Q2_0.gguf.part").delete()
        model
    }

    /** The native inference engine ships inside the APK; only the GGUF is downloaded. */
    suspend fun installRuntime(onProgress: (Progress) -> Unit = {}): File = withContext(Dispatchers.IO) {
        val abi = Build.SUPPORTED_ABIS.firstOrNull { it in SUPPORTED_RUNTIME_ABIS }
            ?: error("Встроенный Bonsai runtime не поддерживает ABI устройства: ${Build.SUPPORTED_ABIS.joinToString()}.")
        val libraryDirectory = installedRuntimeLibDirectory()
        check(isRuntimeInstalled()) {
            "Встроенный Bonsai-движок для ABI $abi отсутствует в APK. Установи корректную сборку MegaAgent."
        }
        onProgress(Progress("Встроенный Bonsai-движок проверен (ABI: $abi)", 1L, 1L))
        libraryDirectory
    }

    private suspend fun download(url: String, partial: File, maxBytes: Long, stage: String, onProgress: (Progress) -> Unit) {
        require(URL(url).protocol == "https") { "Разрешены только HTTPS-загрузки." }
        var offset = partial.takeIf { it.isFile }?.length() ?: 0L
        if (offset > maxBytes) { partial.delete(); offset = 0L }
        var connection: HttpURLConnection? = null
        try {
            currentCoroutineContext().ensureActive()
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 45_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "MegaAgent-Android")
                if (offset > 0L) setRequestProperty("Range", "bytes=$offset-")
            }
            val status = connection.responseCode
            if (status == 416) {
                partial.delete()
                error("$stage: сервер отклонил смещение продолжения; повтори загрузку.")
            }
            require(status == HttpURLConnection.HTTP_OK || status == HttpURLConnection.HTTP_PARTIAL) { "$stage: HTTP $status." }
            val append = status == HttpURLConnection.HTTP_PARTIAL
            if (append && !connection.getHeaderField("Content-Range").orEmpty().startsWith("bytes $offset-")) {
                partial.delete()
                error("$stage: сервер вернул неверный диапазон продолжения.")
            }
            if (offset > 0L && !append) { partial.delete(); offset = 0L }
            val length = connection.contentLengthLong.takeIf { it >= 0L }
            val total = if (append) length?.plus(offset) else length
            require(total == null || total <= maxBytes) { "$stage превышает допустимый размер." }
            var written = offset
            onProgress(Progress(stage, written, total))
            connection.inputStream.use { input ->
                FileOutputStream(partial, append).use { output ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        written += count
                        require(written <= maxBytes) { "$stage превысил допустимый размер." }
                        output.write(buffer, 0, count)
                        onProgress(Progress(stage, written, total))
                    }
                    output.fd.sync()
                }
            }
            if (total != null) check(written == total) { "$stage загрузился не полностью." }
        } finally { connection?.disconnect() }
    }

    private fun requireFreeSpace(requiredBytes: Long) {
        val available = StatFs(root.absolutePath).availableBytes
        require(available >= requiredBytes) {
            "Для установки Bonsai нужно ещё ${requiredBytes / 1_000_000_000L} ГБ свободного места."
        }
    }

    private fun promote(source: File, target: File) {
        val backup = File(target.parentFile, target.name + ".old")
        if (backup.exists()) backup.delete()
        if (target.exists()) check(target.renameTo(backup)) { "Не удалось сохранить прежний файл." }
        if (!source.renameTo(target)) {
            if (backup.exists()) backup.renameTo(target)
            error("Не удалось завершить установку.")
        }
        backup.delete()
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        // Primary MegaAgent model: PrismML Ternary Bonsai 2 4B, GGUF Q2_0.
        const val MODEL_REPOSITORY = "prism-ml/Ternary-Bonsai-2-4B-gguf"
        const val MODEL_REVISION = "8d6557168168f91ea6697a4a49ed2ef622b53adb"
        const val MODEL_FILE = "Ternary-Bonsai-2-4B-Q2_0.gguf"
        const val MODEL_SHA256 = "64a5183b44921bdb5ac4a6f5f92007821d6ebe5c66997d3c147fd214ab9433d4"
        const val MODEL_URL = "https://huggingface.co/$MODEL_REPOSITORY/resolve/$MODEL_REVISION/$MODEL_FILE"
        const val MIN_MODEL_BYTES = 1_100_000_000L
        const val MAX_MODEL_BYTES = 1_400_000_000L
        const val STORAGE_RESERVE_BYTES = 384_000_000L
        private val SUPPORTED_RUNTIME_ABIS = setOf("arm64-v8a", "x86_64")
        private val CORE_RUNTIME_LIBRARIES = listOf(
            "libc++_shared.so",
            "libggml-base.so",
            "libggml-cpu.so",
            "libggml.so",
            "libllama.so",
            "libbonsai_jni.so"
        )
        private val OPENCL_RUNTIME_LIBRARIES = listOf("libOpenCL.so", "libggml-opencl.so")
    }
}
