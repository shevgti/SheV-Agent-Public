package com.shev.agent.model

import android.content.Context
import android.app.ActivityManager
import java.util.Locale

/**
 * Process-wide owner for the native Bonsai handle.
 *
 * The foreground service holds the process alive; this owner keeps the JNI handle
 * reachable even when the Activity/ViewModel is recreated. Loading is serialized so
 * a sticky service restart and an Activity startup cannot load two native models.
 */
internal object BonsaiRuntimeOwner {
    @Volatile
    private var activeBackend: BonsaiNativeBackend? = null

    private val lock = Any()

    fun current(): BonsaiNativeBackend? = activeBackend

    fun loadIfNeeded(context: Context, installer: BonsaiInstallManager): BonsaiNativeBackend =
        synchronized(lock) {
            activeBackend?.let { return@synchronized it }
            val loaded = BonsaiRuntimeLoader.load(context.applicationContext, installer)
            activeBackend = loaded
            loaded
        }

    fun publish(backend: BonsaiNativeBackend) {
        synchronized(lock) {
            if (activeBackend !== backend) {
                val previous = activeBackend
                activeBackend = backend
                previous?.close()
            }
        }
    }

    fun release() {
        synchronized(lock) {
            val previous = activeBackend
            activeBackend = null
            previous?.close()
        }
    }
}

/** Shared loader used by both the ViewModel's first start and a sticky service restart. */
internal object BonsaiRuntimeLoader {
    fun load(context: Context, installer: BonsaiInstallManager): BonsaiNativeBackend {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memoryInfo)
        val candidates = BonsaiMemoryPolicy.contextCandidates(
            availableBytes = memoryInfo.availMem,
            lowMemory = memoryInfo.lowMemory
        )
        check(candidates.isNotEmpty()) {
            "Для запуска Bonsai нужно не менее 2,5 ГБ свободной оперативной памяти. " +
                "Сейчас доступно ${String.format(Locale.US, "%.1f", memoryInfo.availMem / (1024.0 * 1024.0 * 1024.0))} ГБ."
        }

        var lastFailure: Exception? = null
        for (contextSize in candidates) {
            try {
                val backend = BonsaiNativeBackend.load(
                    installer.installedRuntimeLibDirectory(),
                    installer.installedModelFile(),
                    contextSize = contextSize
                )
                try {
                    val smoke = backend.generate("Ответь одним словом: готов", 12)
                    check(smoke.isNotBlank()) {
                        "Bonsai не прошла короткий тест генерации при контексте $contextSize."
                    }
                    return backend
                } catch (failure: Exception) {
                    backend.close()
                    throw failure
                }
            } catch (failure: Exception) {
                lastFailure?.let(failure::addSuppressed)
                lastFailure = failure
            }
        }
        throw IllegalStateException("Не удалось запустить Bonsai даже с уменьшенным контекстом.", lastFailure)
    }
}
