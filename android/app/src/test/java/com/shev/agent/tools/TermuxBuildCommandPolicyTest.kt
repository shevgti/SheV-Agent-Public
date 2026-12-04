package com.shev.agent.tools

import org.junit.Assert.*
import org.junit.Test

class TermuxBuildCommandPolicyTest {
    @Test fun doctorUsesOnlyFixedOperation() {
        assertArrayEquals(arrayOf("doctor"), TermuxBuildCommandPolicy.arguments(TermuxBuildCommandPolicy.Command.Doctor))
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
}
