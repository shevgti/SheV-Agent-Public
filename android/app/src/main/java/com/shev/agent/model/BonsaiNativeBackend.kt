package com.shev.agent.model

import android.os.SystemClock
import android.util.Log
import java.io.Closeable
import java.io.File

/** Owns one loaded native Bonsai model. Calls are serialized across all specialist roles. */
internal class BonsaiNativeBackend private constructor(private var handle: Long) : Closeable {
    @Synchronized
    fun generate(prompt: String, maxTokens: Int = 256): String {
        check(handle != 0L) { "Bonsai backend is closed." }
        require(prompt.isNotBlank())
        // Qwen3.5 chat format: separate system/user roles and explicitly disable
        // thinking with the empty think block used by the official chat template.
        val chatPrompt = "<|im_start|>system\nТы — MegaAgent, локальный ИИ-агент на Bonsai. Отвечай по-русски, естественно и прямо. Выполняй доступные действия через host-инструменты, не выдумывай результаты. Не выводи внутренние рассуждения или содержимое блока think.\n<|im_end|>\n" +
            "<|im_start|>user\n$prompt<|im_end|>\n" +
            "<|im_start|>assistant\n<think>\n\n</think>\n\n"
        val requestedTokens = maxTokens.coerceIn(1, 2048)
        val startedAt = SystemClock.elapsedRealtime()
        val raw = BonsaiJni.nativeGenerate(handle, chatPrompt, requestedTokens)
        Log.i(
            "BonsaiPerf",
            "generation_ms=${SystemClock.elapsedRealtime() - startedAt} requested_tokens=$requestedTokens output_chars=${raw.length}"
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
        fun load(runtimeLibDirectory: File, modelFile: File, contextSize: Int = 2048): BonsaiNativeBackend {
            require(modelFile.isFile) { "Файл Bonsai GGUF не найден." }
            require(contextSize in 512..8192) { "Недопустимый размер контекста." }
            if (!librariesLoaded) {
                listOf("libc++_shared.so", "libggml-base.so", "libggml-cpu.so", "libggml.so", "libllama.so", "libbonsai_jni.so").forEach { name ->
                    val library = File(runtimeLibDirectory, name)
                    require(library.isFile) { "Не найдена библиотека $name." }
                    System.load(library.absolutePath)
                }
                librariesLoaded = true
            }
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
            val nativeHandle = BonsaiJni.nativeLoad(modelFile.absolutePath, contextSize, threads)
            check(nativeHandle != 0L) { "llama.cpp не смог загрузить Bonsai GGUF." }
            return BonsaiNativeBackend(nativeHandle)
        }
    }
}

private object BonsaiJni {
    @JvmStatic external fun nativeLoad(modelPath: String, contextSize: Int, threads: Int): Long
    @JvmStatic external fun nativeGenerate(handle: Long, prompt: String, maxTokens: Int): String
    @JvmStatic external fun nativeRelease(handle: Long)
}
