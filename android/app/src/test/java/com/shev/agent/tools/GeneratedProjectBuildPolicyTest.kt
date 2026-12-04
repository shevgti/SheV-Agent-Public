package com.shev.agent.tools

import org.junit.Assert.*
import org.junit.Test

class GeneratedProjectBuildPolicyTest {
    private val valid = mapOf(
        "settings.gradle.kts" to "rootProject.name = \"Demo\"\ninclude(\":app\")",
        "build.gradle.kts" to "plugins { id(\"com.android.application\") version \"8.7.3\" apply false }",
        "app/build.gradle.kts" to "plugins { id(\"com.android.application\") }",
        "app/src/main/AndroidManifest.xml" to "<manifest package=\"example.demo\"/>",
        "app/src/main/java/example/MainActivity.kt" to "package example"
    )

    @Test fun acceptsCompleteTextAndroidProject() {
        val result = GeneratedProjectBuildPolicy.validate("new-year-timer", valid)
        assertTrue(result.accepted)
        assertTrue(result.totalBytes > 0)
    }

    @Test fun rejectsTraversalAndAbsolutePaths() {
        for (path in listOf("../settings.gradle.kts", "/tmp/file.kt", "app/../../x.kt", "app\\x.kt")) {
            assertFalse(path, GeneratedProjectBuildPolicy.isSafeRelativePath(path))
        }
    }

    @Test fun rejectsBuildCachesAndLocalSecretsFiles() {
        assertFalse(GeneratedProjectBuildPolicy.isSafeRelativePath("app/build/generated.kt"))
        assertFalse(GeneratedProjectBuildPolicy.validate("demo", valid + ("local.properties" to "sdk.dir=/tmp")).accepted)
        assertFalse(GeneratedProjectBuildPolicy.validate("demo", valid + ("app/release.jks" to "binary")).accepted)
    }

    @Test fun rejectsSecretLikeContent() {
        val files = valid + ("app/src/main/java/example/Config.kt" to "val api_key = \"ghp_abcdefghijklmnopqrstuvwxyz123456\"")
        assertEquals("SECRET_LIKE_CONTENT", GeneratedProjectBuildPolicy.validate("demo", files).reason)
    }

    @Test fun rejectsMissingGradleProjectFiles() {
        assertEquals("INCOMPLETE_ANDROID_PROJECT", GeneratedProjectBuildPolicy.validate("demo", valid - "app/build.gradle.kts").reason)
    }

    @Test fun rejectsInvalidProjectIds() {
        for (id in listOf("../demo", "Demo", "a".repeat(49), "demo/path")) {
            assertEquals("INVALID_PROJECT_ID", GeneratedProjectBuildPolicy.validate(id, valid).reason)
        }
    }

    @Test fun rejectsOversizedFilesAndProjects() {
        val tooLarge = valid + ("app/src/main/java/example/Big.kt" to "x".repeat(GeneratedProjectBuildPolicy.MAX_FILE_BYTES + 1))
        assertEquals("FILE_TOO_LARGE", GeneratedProjectBuildPolicy.validate("demo", tooLarge).reason)
        val many = valid + (1..10).associate { "app/src/main/java/example/File$it.kt" to "x".repeat(900_000) }
        assertEquals("PROJECT_TOO_LARGE", GeneratedProjectBuildPolicy.validate("demo", many).reason)
    }
}
