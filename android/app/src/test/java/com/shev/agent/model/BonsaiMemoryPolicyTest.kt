package com.shev.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BonsaiMemoryPolicyTest {
    @Test fun fourGiBAvailableUsesReducedContextInsteadOfFiveGiBRejection() {
        assertEquals(
            listOf(2048, 1024),
            BonsaiMemoryPolicy.contextCandidates(4L * 1024L * 1024L * 1024L, lowMemory = false)
        )
    }

    @Test fun highMemoryCanTryFullContextFirst() {
        assertEquals(
            listOf(4096, 2048, 1024),
            BonsaiMemoryPolicy.contextCandidates(5L * 1024L * 1024L * 1024L, lowMemory = false)
        )
    }

    @Test fun marginalMemoryUsesSmallContext() {
        assertEquals(
            listOf(1024),
            BonsaiMemoryPolicy.contextCandidates(3L * 1024L * 1024L * 1024L - 1L, lowMemory = false)
        )
    }

    @Test fun insufficientOrSystemLowMemoryIsRejected() {
        assertTrue(BonsaiMemoryPolicy.contextCandidates(2L * 1024L * 1024L * 1024L, false).isEmpty())
        assertTrue(BonsaiMemoryPolicy.contextCandidates(4L * 1024L * 1024L * 1024L, true).isEmpty())
    }
}
