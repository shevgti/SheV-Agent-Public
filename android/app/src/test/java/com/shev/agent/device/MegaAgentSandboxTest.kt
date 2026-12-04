package com.shev.agent.device

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MegaAgentSandboxTest {
    @Test
    fun createsReadsBackAndConfinesFileToExpectedSandboxPath() {
        val root = Files.createTempDirectory("megaagent-sandbox-test").toFile()
        try {
            val sandbox = MegaAgentSandbox(root)
            val expectedPath = root.canonicalFile.resolve("probe.txt").absolutePath
            val written = sandbox.execute("write_file", "probe.txt", "MegaAgent sandbox read-back OK")
            val read = sandbox.execute("read_file", "probe.txt")

            assertTrue(written.contains("created=true"))
            assertTrue(written.contains("read_back_verified=true"))
            assertTrue(written.contains("path=$expectedPath"))
            assertTrue(read.contains("path=$expectedPath"))
            assertTrue(read.endsWith("content=MegaAgent sandbox read-back OK"))
            assertEquals(expectedPath, root.canonicalFile.resolve("probe.txt").absolutePath)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsTraversalAndNeverOverwritesAnExistingFile() {
        val root = Files.createTempDirectory("megaagent-sandbox-policy-test").toFile()
        try {
            val sandbox = MegaAgentSandbox(root)
            val traversal = runCatching { sandbox.execute("read_file", "../outside.txt") }
            assertTrue(traversal.isFailure)

            sandbox.execute("write_file", "fixed.txt", "original")
            val overwrite = runCatching { sandbox.execute("write_file", "fixed.txt", "replacement") }
            assertTrue(overwrite.isFailure)
            assertTrue(sandbox.execute("read_file", "fixed.txt").endsWith("content=original"))
        } finally {
            root.deleteRecursively()
        }
    }
    @Test
    fun replacesExistingProjectFileAtomicallyInsideSandbox() {
        val root = Files.createTempDirectory("megaagent-sandbox-replace-test").toFile()
        try {
            val sandbox = MegaAgentSandbox(root)
            sandbox.execute("write_file", "projects/demo/MainActivity.kt", "class MainActivity")
            val replaced = sandbox.execute("replace_file", "projects/demo/MainActivity.kt", "class MainActivity { fun main() = Unit }")
            assertTrue(replaced.contains("replaced=true"))
            assertTrue(replaced.contains("read_back_verified=true"))
            assertTrue(sandbox.execute("read_file", "projects/demo/MainActivity.kt").endsWith("content=class MainActivity { fun main() = Unit }"))
        } finally {
            root.deleteRecursively()
        }
    }

}
