package com.shev.agent.model

import org.junit.Assert.assertEquals
import org.junit.Test

class BonsaiMemoryPolicyTest {
    @Test fun fourGiBAvailableStartsWithBalancedContextAndCanFallBack() {
        assertEquals(
            listOf(1024, 2048, 512),
            BonsaiMemoryPolicy.contextCandidates(4L * 1024L * 1024L * 1024L, lowMemory = false)
        )
    }

    @Test fun highMemoryTriesBalancedAndFullContextWithoutHardFiveGiBGate() {
        assertEquals(
            listOf(2048, 4096, 1024, 512),
            BonsaiMemoryPolicy.contextCandidates(5L * 1024L * 1024L * 1024L, lowMemory = false)
        )
    }

    @Test fun lowMemoryWarningSelectsSmallProfileInsteadOfBlockingStartup() {
        assertEquals(
            listOf(512),
            BonsaiMemoryPolicy.contextCandidates(8L * 1024L * 1024L * 1024L, lowMemory = true)
        )
    }

    @Test fun veryLowAvailableMemoryStillAttemptsSmallestSupportedContext() {
        assertEquals(
            listOf(512),
            BonsaiMemoryPolicy.contextCandidates(256L * 1024L * 1024L, lowMemory = false)
        )
    }

    @Test fun marginalMemoryCanTrySmallProfiles() {
        assertEquals(
            listOf(512, 1024),
            BonsaiMemoryPolicy.contextCandidates(2L * 1024L * 1024L * 1024L, lowMemory = false)
        )
    }
}
