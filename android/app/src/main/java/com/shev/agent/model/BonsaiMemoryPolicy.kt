package com.shev.agent.model

/** Selects a starting context profile from current Android memory pressure. */
internal object BonsaiMemoryPolicy {
    private const val GIB = 1024L * 1024L * 1024L

    /**
     * Never rejects a device because it misses an arbitrary free-RAM threshold.
     * Start with a conservative context under pressure and let native allocation
     * report whether that profile can actually be created.
     */
    fun contextCandidates(availableBytes: Long, lowMemory: Boolean): List<Int> {
        if (lowMemory) return listOf(512)
        return when {
            availableBytes >= 4_750L * 1024L * 1024L -> listOf(2048, 4096, 1024, 512)
            availableBytes >= 3L * GIB -> listOf(1024, 2048, 512)
            availableBytes >= 2L * GIB -> listOf(512, 1024)
            else -> listOf(512)
        }
    }
}
