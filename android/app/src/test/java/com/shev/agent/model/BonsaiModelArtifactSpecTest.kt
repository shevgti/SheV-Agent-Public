package com.shev.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BonsaiModelArtifactSpecTest {
    @Test
    fun primaryModelIsPinnedTernaryBonsai2FourB() {
        assertEquals("prism-ml/Ternary-Bonsai-2-4B-gguf", BonsaiInstallManager.MODEL_REPOSITORY)
        assertEquals("8d6557168168f91ea6697a4a49ed2ef622b53adb", BonsaiInstallManager.MODEL_REVISION)
        assertEquals("Ternary-Bonsai-2-4B-Q2_0.gguf", BonsaiInstallManager.MODEL_FILE)
        assertEquals(
            "64a5183b44921bdb5ac4a6f5f92007821d6ebe5c66997d3c147fd214ab9433d4",
            BonsaiInstallManager.MODEL_SHA256
        )
        assertTrue(BonsaiInstallManager.MIN_MODEL_BYTES < 1_210_000_000L)
        assertTrue(BonsaiInstallManager.MAX_MODEL_BYTES > 1_210_000_000L)
        assertTrue(BonsaiInstallManager.MAX_MODEL_BYTES < 1_500_000_000L)
    }
}
