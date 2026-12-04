package com.shev.agent.tools

import org.junit.Assert.*
import org.junit.Test

class TermuxBuildCommandPolicyTest {
    @Test fun doctorUsesOnlyFixedOperation() {
        assertArrayEquals(arrayOf("doctor"), TermuxBuildCommandPolicy.arguments(TermuxBuildCommandPolicy.Command.Doctor))
        assertArrayEquals(arrayOf("bootstrap"), TermuxBuildCommandPolicy.arguments(TermuxBuildCommandPolicy.Command.Bootstrap))
    }

    @Test fun buildAcceptsOnlySafeProjectIdentifiers() {
        assertArrayEquals(
            arrayOf("build", "new-year-timer"),
            TermuxBuildCommandPolicy.arguments(TermuxBuildCommandPolicy.Command.Build("new-year-timer"))
        )
        for (invalid in listOf("../demo", "Demo", "a/b", "x;id", "a".repeat(49))) {
            assertNull(invalid, TermuxBuildCommandPolicy.arguments(TermuxBuildCommandPolicy.Command.Build(invalid)))
        }
    }

    @Test fun cancelAcceptsOnlyOpaqueSafeBuildIds() {
        assertArrayEquals(
            arrayOf("cancel", "build_123"),
            TermuxBuildCommandPolicy.arguments(TermuxBuildCommandPolicy.Command.Cancel("build_123"))
        )
        for (invalid in listOf("../1", "x;id", "a b", "a".repeat(65))) {
            assertNull(invalid, TermuxBuildCommandPolicy.arguments(TermuxBuildCommandPolicy.Command.Cancel(invalid)))
        }
    }

    @Test fun modelCannotSupplyShellOrGradleArguments() {
        assertNull(TermuxBuildCommandPolicy.arguments(TermuxBuildCommandPolicy.Command.Build("demo assembleDebug")))
        assertNull(TermuxBuildCommandPolicy.arguments(TermuxBuildCommandPolicy.Command.Build("demo && id")))
    }
    @Test fun fullShellCommandIsAvailableOnlyAsAnExplicitShellVariant() {
        val shell = TermuxBuildCommandPolicy.Command.Shell("python --version", "~/projects")
        assertArrayEquals(arrayOf("-lc", "python --version"), TermuxBuildCommandPolicy.arguments(shell))
        assertEquals(TermuxBuildCommandPolicy.TERMUX_BASH_PATH, TermuxBuildCommandPolicy.executablePath(shell))
        assertEquals("~/projects", TermuxBuildCommandPolicy.workingDirectory(shell))
    }

    @Test fun fullShellRejectsEmptyOversizedAndNulCommands() {
        assertNull(TermuxBuildCommandPolicy.arguments(TermuxBuildCommandPolicy.Command.Shell(" ")))
        assertNull(TermuxBuildCommandPolicy.arguments(TermuxBuildCommandPolicy.Command.Shell("x".repeat(16_001))))
        assertNull(TermuxBuildCommandPolicy.arguments(TermuxBuildCommandPolicy.Command.Shell(String(charArrayOf('e', 'c', 'h', 'o', 0.toChar(), 'b', 'a', 'd')))))
    }

    @Test fun shellWorkingDirectoryIsBoundedAndNonEmpty() {
        assertNull(TermuxBuildCommandPolicy.arguments(TermuxBuildCommandPolicy.Command.Shell("pwd", "")))
        assertNull(TermuxBuildCommandPolicy.arguments(TermuxBuildCommandPolicy.Command.Shell("pwd", "x".repeat(1_025))))
    }

}
