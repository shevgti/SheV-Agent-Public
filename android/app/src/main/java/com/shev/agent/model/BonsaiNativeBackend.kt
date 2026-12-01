package com.shev.agent.model

import java.io.Closeable
import java.io.File

/** Owns one loaded native Bonsai model. Calls are serialized across all specialist roles. */
internal class BonsaiNativeBackend private constructor(
    private var handle: Long,
    private val modelFile: File,
    override val contextSize: Int,
    private val threads: Int
) : Closeable, BonsaiHarnessModel {
    val accelerationStatus: String
        @Synchronized get() {
            check(handle != 0L) { "Bonsai backend is closed." }
            return BonsaiJni.nativeRuntimeInfo(handle)
        }

    fun modelInfo(): String {
        check(handle != 0L) { "Bonsai backend is closed." }
        return buildString {
            appendLine("Модель: Ternary Bonsai 2 4B (GGUF Q2_0).")
            appendLine("Репозиторий: ${BonsaiInstallManager.MODEL_REPOSITORY}.")
            appendLine("Revision: ${BonsaiInstallManager.MODEL_REVISION}.")
            appendLine("Файл: ${modelFile.name}; размер: ${modelFile.length()} байт.")
            appendLine("Контекст runtime: ${contextSize} токенов.")
            appendLine("Потоки CPU: ${threads}.")
            appendLine("Sampler: temperature=1.0, top_p=0.95, top_k=20, min_p=0.05, repetition_penalty=1.0.")
            appendLine("Максимум генерации за вызов: ${(contextSize - 1).coerceAtMost(4_096)} токенов (ограничен размером контекста и памятью устройства).")
            appendLine("Ускорение: ${accelerationStatus}.")
        }.trim()
    }

    fun generate(prompt: String): String = generate(prompt, 1_024)

    @Synchronized
    override fun generate(prompt: String, maxTokens: Int): String {
        check(handle != 0L) { "Bonsai backend is closed." }
        require(prompt.isNotBlank()) { "Пустой prompt передан в BonsaiNativeBackend.generate(): проверь формирование запроса MegaAgent." }
        // Qwen3.5 chat format: separate system/user roles and explicitly disable
        // thinking with the empty think block used by the official chat template.
        val chatPrompt = "<|im_start|>system\nТы — MegaAgent, универсальный помощник на локальной модели Ternary Bonsai 2 4B. Отвечай на языке пользователя, естественно и прямо. Выполняй доступные действия через host-инструменты, не выдумывай результаты. Виджеты показывай или изменяй только по прямому запросу пользователя; не спрашивай о виджетах по умолчанию. Не выводи внутренние рассуждения или содержимое блока think.\n<|im_end|>\n" +
            "<|im_start|>user\n$prompt<|im_end|>\n" +
            "<|im_start|>assistant\n<think>\n\n</think>\n\n"
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val effectiveBudget = maxTokens.coerceIn(1, 2048)
        val raw = BonsaiJni.nativeGenerate(handle, chatPrompt, effectiveBudget)
        val elapsedMs = android.os.SystemClock.elapsedRealtime() - startedAt
        val estimatedWords = raw.trim().split(Regex("\\s+")).count { it.isNotBlank() }
        android.util.Log.i(
            "MegaAgent-Bonsai",
            "generation_ms=" + elapsedMs +
                " prompt_chars=" + chatPrompt.length +
                " max_tokens=" + effectiveBudget +
                " output_chars=" + raw.length +
                " estimated_words=" + estimatedWords +
                " context=" + contextSize +
                " threads=" + threads +
                " acceleration=" + accelerationStatus
        )
        return raw
            .replace(Regex("(?s)<think>.*?(?:</think>|$)"), "")
            .replace("<|im_end|>", "")
            .replace("<|fim_suffix|>", "")
            .trim()
    }

    @Synchronized
    override fun close() {
        if (handle != 0L) {
            BonsaiJni.nativeRelease(handle)
            handle = 0L
        }
    }

    companion object {
        @Volatile private var librariesLoaded = false

        @Synchronized
        fun load(runtimeLibDirectory: File, modelFile: File, contextSize: Int = 4096): BonsaiNativeBackend {
            require(modelFile.isFile) { "Файл Bonsai GGUF не найден." }
            require(contextSize in 512..8192) { "Недопустимый размер контекста." }
            if (!librariesLoaded) {
                listOf("libc++_shared.so", "libggml-base.so", "libggml-cpu.so", "libggml.so", "libllama.so", "libbonsai_jni.so").forEach { name ->
                    val library = File(runtimeLibDirectory, name)
                    require(library.isFile) { "Не найдена библиотека $name." }
                    System.load(library.absolutePath)
                }
                // OpenCL is an optional acceleration backend. The emulator uses CPU-only x86_64.
                File(runtimeLibDirectory, "libOpenCL.so").takeIf { it.isFile }?.let {
                    System.load(it.absolutePath)
                }
                librariesLoaded = true
            }
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
            val nativeHandle = BonsaiJni.nativeLoad(modelFile.absolutePath, runtimeLibDirectory.absolutePath, contextSize, threads)
            check(nativeHandle != 0L) { "llama.cpp не смог загрузить Bonsai GGUF." }
            return BonsaiNativeBackend(nativeHandle, modelFile, contextSize, threads)
        }
    }
}

private object BonsaiJni {
    @JvmStatic external fun nativeLoad(modelPath: String, runtimeDirectory: String, contextSize: Int, threads: Int): Long
    @JvmStatic external fun nativeGenerate(handle: Long, prompt: String, maxTokens: Int): String
    @JvmStatic external fun nativeRuntimeInfo(handle: Long): String
    @JvmStatic external fun nativeRelease(handle: Long)
}
