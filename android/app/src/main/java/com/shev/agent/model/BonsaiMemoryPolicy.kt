package com.shev.agent.model

/** Memory-aware Bonsai profiles. Android's available RAM is more useful than total device RAM. */
internal object BonsaiMemoryPolicy {
    private const val GIB = 1024L * 1024L * 1024L
    const val MINIMUM_AVAILABLE_BYTES = 2_500L * 1024L * 1024L

    /**
     * 4 GiB free selects a 2K context rather than rejecting the device for not having 5 GiB.
     * The 4K profile is reserved for devices with at least 4.75 GiB currently available.
     */
    fun contextCandidates(availableBytes: Long, lowMemory: Boolean): List<Int> {
        if (lowMemory || availableBytes < MINIMUM_AVAILABLE_BYTES) return emptyList()
        return when {
            availableBytes >= 4_750L * 1024L * 1024L -> listOf(4096, 2048, 1024)
            availableBytes >= 3L * GIB -> listOf(2048, 1024)
            else -> listOf(1024)
        }
    }
}
