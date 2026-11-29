package com.shev.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelArtifactSpecTest {
    @Test
    fun gemmaArtifactUsesPinnedPublicRevisionAndIntegrityHash() {
        val artifact = ModelArtifactSpec.GEMMA_4_E4B_IT

        assertEquals("litert-community/gemma-4-E4B-it-litert-lm", artifact.repository)
        assertEquals("28299f30ee4d43294517a4ac93abd6163412f07f", artifact.revision)
        assertEquals("gemma-4-E4B-it.litertlm", artifact.fileName)
        assertEquals(
            "0b2a8980ce155fd97673d8e820b4d29d9c7d99b8fa6806f425d969b145bd52e0",
            artifact.sha256
        )
        assertEquals("Apache-2.0", artifact.license)
        assertEquals(8, artifact.minimumRamGb)
    }

    @Test
    fun downloadUrlCannotAccidentallyFollowMutableMain() {
        val artifact = ModelArtifactSpec.GEMMA_4_E4B_IT

        assertEquals(
            "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/28299f30ee4d43294517a4ac93abd6163412f07f/gemma-4-E4B-it.litertlm",
            artifact.downloadUrl
        )
        assertTrue(artifact.downloadUrl.contains(artifact.revision))
        assertTrue(!artifact.downloadUrl.contains("/resolve/main/"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun mutableRevisionIsRejected() {
        ModelArtifactSpec(
            repository = "owner/model",
            revision = "main",
            fileName = "model.litertlm",
            sha256 = "a".repeat(64),
            displaySize = "1 GB",
            minimumRamGb = 8,
            license = "Apache-2.0"
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun malformedIntegrityHashIsRejected() {
        ModelArtifactSpec(
            repository = "owner/model",
            revision = "28299f30ee4d43294517a4ac93abd6163412f07f",
            fileName = "model.litertlm",
            sha256 = "not-a-hash",
            displaySize = "1 GB",
            minimumRamGb = 8,
            license = "Apache-2.0"
        )
    }
    @Test(expected = IllegalArgumentException::class)
    fun pathTraversalFilenameIsRejected() {
        ModelArtifactSpec(
            repository = "owner/model",
            revision = "28299f30ee4d43294517a4ac93abd6163412f07f",
            fileName = "../outside.litertlm",
            sha256 = "a".repeat(64),
            displaySize = "1 GB",
            minimumRamGb = 8,
            license = "Apache-2.0"
        )
    }

}
