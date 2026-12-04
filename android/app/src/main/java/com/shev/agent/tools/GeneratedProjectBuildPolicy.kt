package com.shev.agent.tools

/** Validates a text-only Android project snapshot before it is sent to the isolated CI builder. */
object GeneratedProjectBuildPolicy {
    const val MAX_FILES = 256
    const val MAX_FILE_BYTES = 1_048_576
    const val MAX_TOTAL_BYTES = 8 * 1_048_576
    private val projectIdPattern = Regex("[a-z0-9][a-z0-9-]{0,47}")
    private val secretPatterns = listOf(
        Regex("""(?i)(api[_-]?key|access[_-]?token|client[_-]?secret|password)\s*[:=]\s*["'][^"']{8,}["']"""),
        Regex("""gh[pousr]_[A-Za-z0-9]{20,}"""),
        Regex("""-----BEGIN (RSA |EC |OPENSSH )?PRIVATE KEY-----"""),
        Regex("""\bAKIA[0-9A-Z]{16}\b""")
    )
    private val forbiddenNames = setOf("local.properties", "keystore.properties")

    data class Validation(val accepted: Boolean, val reason: String? = null, val totalBytes: Int = 0)

    fun validate(projectId: String, files: Map<String, String>): Validation {
        if (!projectIdPattern.matches(projectId)) return Validation(false, "INVALID_PROJECT_ID")
        if (files.isEmpty() || files.size > MAX_FILES) return Validation(false, "INVALID_FILE_COUNT")
        var total = 0
        for ((path, content) in files) {
            if (!isSafeRelativePath(path)) return Validation(false, "UNSAFE_PATH")
            val name = path.substringAfterLast('/').lowercase()
            if (name in forbiddenNames || name.endsWith(".jks") || name.endsWith(".keystore") ||
                name.endsWith(".p12") || name.endsWith(".pfx")
            ) return Validation(false, "SENSITIVE_FILE")
            val bytes = content.toByteArray(Charsets.UTF_8).size
            if (bytes > MAX_FILE_BYTES) return Validation(false, "FILE_TOO_LARGE")
            total += bytes
            if (total > MAX_TOTAL_BYTES) return Validation(false, "PROJECT_TOO_LARGE")
            if (secretPatterns.any { it.containsMatchIn(content) }) return Validation(false, "SECRET_LIKE_CONTENT")
        }
        val hasSettings = files.containsKey("settings.gradle") || files.containsKey("settings.gradle.kts")
        val hasRootBuild = files.containsKey("build.gradle") || files.containsKey("build.gradle.kts")
        val hasAppBuild = files.containsKey("app/build.gradle") || files.containsKey("app/build.gradle.kts")
        if (!hasSettings || !hasRootBuild || !hasAppBuild) return Validation(false, "INCOMPLETE_ANDROID_PROJECT")
        return Validation(true, totalBytes = total)
    }

    fun isSafeRelativePath(path: String): Boolean {
        if (path.isBlank() || path.length > 240 || path.startsWith('/') ||
            path.contains('\\') || path.contains(':') || path.any { it.code < 0x20 }
        ) return false
        val segments = path.split('/')
        if (segments.any { it.isBlank() || it == "." || it == ".." }) return false
        if (segments.any { it.equals(".git", true) || it.equals(".gradle", true) || it.equals("build", true) }) return false
        return path.endsWith(".kt") || path.endsWith(".java") || path.endsWith(".xml") ||
            path.endsWith(".gradle") || path.endsWith(".kts") || path.endsWith(".properties") ||
            path.endsWith(".pro") || path.endsWith(".txt") || path.endsWith(".json") ||
            path.endsWith(".md") || path.endsWith(".png") || path.endsWith(".jpg") ||
            path.endsWith(".webp") || path.endsWith(".svg")
    }
}
