package com.shev.agent.tools

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class TermuxBuildResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val hostError: String? = null
) {
    val succeeded: Boolean get() = exitCode == 0 && hostError == null
}

/**
 * Bridge to Termux RUN_COMMAND. Build operations use a fixed runner. Shell operations
 * deliberately expose the user's Termux account and must remain disabled until the
 * user enables full Termux access in MegaAgent and grants the Android permission.
 */
object TermuxBuildBridge {
    const val TERMUX_PACKAGE = "com.termux"
    const val RUN_COMMAND_PERMISSION = "com.termux.permission.RUN_COMMAND"
    private const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
    private const val RUN_SERVICE = "com.termux.app.RunCommandService"
    private const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
    private const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    private const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    private const val EXTRA_COMMAND_LABEL = "com.termux.RUN_COMMAND_COMMAND_LABEL"
    private const val EXTRA_COMMAND_DESCRIPTION = "com.termux.RUN_COMMAND_COMMAND_DESCRIPTION"
    private const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"
    private const val EXTRA_PLUGIN_RESULT_BUNDLE = "result"
    private const val RESULT_STDOUT = "stdout"
    private const val RESULT_STDERR = "stderr"
    private const val RESULT_EXIT_CODE = "exitCode"
    private const val RESULT_ERR = "err"
    private const val RESULT_ERRMSG = "errmsg"
    private const val CALLBACK_ID = "megaagent.termux.callback_id"
    private const val OUTPUT_LIMIT = 24_000
    private val requestIds = AtomicInteger(40_000)
    private const val PREFS = "megaagent_termux"
    private const val PREF_FULL_ACCESS = "full_access_enabled"
    private const val PREF_AUDIT_LOG = "audit_log"
    private const val MAX_AUDIT_ENTRIES = 40

    fun isFullAccessEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_FULL_ACCESS, true)

    fun setFullAccessEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(PREF_FULL_ACCESS, enabled)
            .apply()
    }


    suspend fun installRunner(context: Context): TermuxBuildResult {
        val script = try {
            context.assets.open("megaagent-build").bufferedReader().use { it.readText() }
        } catch (failure: Exception) {
            return TermuxBuildResult(-1, "", "", "В APK отсутствует скрипт локального сборщика: " + (failure.message ?: "ошибка чтения asset"))
        }
        val compressed = java.io.ByteArrayOutputStream().use { output ->
            java.util.zip.GZIPOutputStream(output).use { gzip ->
                gzip.write(script.toByteArray(Charsets.UTF_8))
            }
            output.toByteArray()
        }
        val encoded = android.util.Base64.encodeToString(compressed, android.util.Base64.NO_WRAP)
        val command = listOf(
            "set -e",
            "mkdir -p \"\$HOME/.megaagent/bin\"",
            "runner=\"\$HOME/.megaagent/bin/megaagent-build\"",
            "if [ -f \"\$runner\" ]; then cp -p \"\$runner\" \"\$runner.bak\"; fi",
            "printf '%s' '$encoded' | base64 -d | gzip -dc > \"\$runner.tmp\"",
            "chmod 700 \"\$runner.tmp\" && mv \"\$runner.tmp\" \"\$runner\" && test -x \"\$runner\" && echo RUNNER_INSTALLED"
        ).joinToString(" && ")
        if (command.length > TermuxBuildCommandPolicy.MAX_SHELL_COMMAND_LENGTH) {
            return TermuxBuildResult(-1, "", "", "Скрипт локального сборщика превышает лимит безопасной передачи.")
        }
        return execute(
            context,
            TermuxBuildCommandPolicy.Command.Shell(command),
            timeoutMs = 60_000L
        )
    }

    fun auditLog(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_AUDIT_LOG, "[]") ?: "[]"
        val array = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            runCatching {
                val entry = array.getJSONObject(index)
                val timestamp = java.time.Instant.ofEpochMilli(entry.optLong("time")).toString()
                "$timestamp | exit=${entry.optInt("exit", -1)} | ${entry.optLong("durationMs")}ms | ${entry.optString("cwd")} | ${entry.optString("command")}"
            }.getOrNull()
        }.asReversed()
    }

    private fun recordAudit(context: Context, command: TermuxBuildCommandPolicy.Command, exitCode: Int, durationMs: Long) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = runCatching { org.json.JSONArray(prefs.getString(PREF_AUDIT_LOG, "[]")) }.getOrNull()
            ?: org.json.JSONArray()
        val newArray = org.json.JSONArray()
        val start = (current.length() - MAX_AUDIT_ENTRIES + 1).coerceAtLeast(0)
        for (index in start until current.length()) {
            newArray.put(current.getJSONObject(index))
        }
        val rawCommand = when (command) {
            TermuxBuildCommandPolicy.Command.Doctor -> "doctor"
            TermuxBuildCommandPolicy.Command.Bootstrap -> "bootstrap"
            is TermuxBuildCommandPolicy.Command.Build -> "build ${command.projectId}"
            is TermuxBuildCommandPolicy.Command.Cancel -> "cancel ${command.buildId}"
            is TermuxBuildCommandPolicy.Command.Shell -> command.command
        }
        val safeCommand = rawCommand
            .replace(Regex("(?i)(authorization\\s*:\\s*bearer\\s+)[^\\s]+"), "$1[REDACTED]")
            .replace(Regex("(?i)(token|password|passwd|secret|api[_-]?key)(\\s*[=:]\\s*)[^\\s]+"), "$1$2[REDACTED]")
            .take(180)
        val cwd = if (command is TermuxBuildCommandPolicy.Command.Shell) command.workingDirectory else "~/"
        newArray.put(
            org.json.JSONObject()
                .put("time", System.currentTimeMillis())
                .put("exit", exitCode)
                .put("durationMs", durationMs.coerceAtLeast(0))
                .put("cwd", cwd.take(100))
                .put("command", safeCommand)
        )
        prefs.edit().putString(PREF_AUDIT_LOG, newArray.toString()).apply()
    }

    private val pending = ConcurrentHashMap<String, CompletableDeferred<TermuxBuildResult>>()

    sealed interface Availability {
        data object Ready : Availability
        data object TermuxMissing : Availability
        data object PermissionMissing : Availability
    }

    fun availability(context: Context): Availability {
        val installed = runCatching {
            context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        }.isSuccess
        if (!installed) return Availability.TermuxMissing
        if (ContextCompat.checkSelfPermission(context, RUN_COMMAND_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            return Availability.PermissionMissing
        }
        return Availability.Ready
    }

    suspend fun execute(
        context: Context,
        command: TermuxBuildCommandPolicy.Command,
        timeoutMs: Long = 20 * 60 * 1000L
    ): TermuxBuildResult {
        if (command is TermuxBuildCommandPolicy.Command.Shell && !isFullAccessEnabled(context)) {
            return TermuxBuildResult(-1, "", "", "Полный доступ к Termux отключён в настройках MegaAgent.")
        }
        when (availability(context)) {
            Availability.TermuxMissing -> return TermuxBuildResult(-1, "", "", "Termux не установлен.")
            Availability.PermissionMissing -> return TermuxBuildResult(
                -1, "", "", "Не выдано разрешение Android на запуск команд в Termux."
            )
            Availability.Ready -> Unit
        }
        val arguments = TermuxBuildCommandPolicy.arguments(command)
            ?: return TermuxBuildResult(-1, "", "", "Недопустимый идентификатор проекта или сборки.")
        val startedAt = System.currentTimeMillis()
        var auditExitCode = -1
        val callbackId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<TermuxBuildResult>()
        pending[callbackId] = deferred
        val callbackIntent = Intent(context, TermuxBuildResultReceiver::class.java)
            .putExtra(CALLBACK_ID, callbackId)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestIds.incrementAndGet(),
            callbackIntent,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE
        )
        val intent = Intent(ACTION_RUN_COMMAND).apply {
            setClassName(TERMUX_PACKAGE, RUN_SERVICE)
            putExtra(EXTRA_COMMAND_PATH, TermuxBuildCommandPolicy.executablePath(command))
            putExtra(EXTRA_ARGUMENTS, arguments)
            putExtra(EXTRA_WORKDIR, TermuxBuildCommandPolicy.workingDirectory(command))
            putExtra(EXTRA_BACKGROUND, true)
            putExtra(EXTRA_COMMAND_LABEL, if (command is TermuxBuildCommandPolicy.Command.Shell) "MegaAgent full Termux shell" else "MegaAgent Android build")
            putExtra(EXTRA_COMMAND_DESCRIPTION, if (command is TermuxBuildCommandPolicy.Command.Shell) "Выполняется команда Bash с включённым полным доступом Termux." else "Выполняется фиксированная команда локального сборщика MegaAgent.")
            putExtra(EXTRA_PENDING_INTENT, pendingIntent)
        }
        try {
            context.startService(intent)
            val result = withTimeout(timeoutMs) { deferred.await() }
            auditExitCode = result.exitCode
            return result
        } catch (failure: SecurityException) {
            return TermuxBuildResult(-1, "", "", "Termux отклонил запуск. Проверьте RUN_COMMAND и allow-external-apps.")
        } finally {
            pending.remove(callbackId)
            pendingIntent.cancel()
            runCatching { recordAudit(context, command, auditExitCode, System.currentTimeMillis() - startedAt) }
        }
    }

    internal fun deliver(intent: Intent?) {
        val callbackId = intent?.getStringExtra(CALLBACK_ID) ?: return
        val bundle = intent.getBundleExtra(EXTRA_PLUGIN_RESULT_BUNDLE)
        val result = if (bundle == null) {
            TermuxBuildResult(-1, "", "", "Termux вернул пустой результат выполнения.")
        } else {
            val hostErr = bundle.getInt(RESULT_ERR, 0)
            val hostMessage = bundle.getString(RESULT_ERRMSG).orEmpty().take(OUTPUT_LIMIT)
            TermuxBuildResult(
                exitCode = bundle.getInt(RESULT_EXIT_CODE, -1),
                stdout = bundle.getString(RESULT_STDOUT).orEmpty().take(OUTPUT_LIMIT),
                stderr = bundle.getString(RESULT_STDERR).orEmpty().take(OUTPUT_LIMIT),
                hostError = if (hostErr != 0 || hostMessage.isNotBlank()) {
                    hostMessage.ifBlank { "Ошибка Termux host: $hostErr" }
                } else null
            )
        }
        pending.remove(callbackId)?.complete(result)
    }
}

class TermuxBuildResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TermuxBuildBridge.deliver(intent)
    }
}
}HOME/.megaagent/bin"; runner="${'
        if (command.length > TermuxBuildCommandPolicy.MAX_SHELL_COMMAND_LENGTH) {
            return TermuxBuildResult(-1, "", "", "Скрипт локального сборщика превышает лимит безопасной передачи.")
        }
        return execute(
            context,
            TermuxBuildCommandPolicy.Command.Shell(command),
            timeoutMs = 60_000L
        )
    }

    fun auditLog(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_AUDIT_LOG, "[]") ?: "[]"
        val array = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            runCatching {
                val entry = array.getJSONObject(index)
                val timestamp = java.time.Instant.ofEpochMilli(entry.optLong("time")).toString()
                "$timestamp | exit=${entry.optInt("exit", -1)} | ${entry.optLong("durationMs")}ms | ${entry.optString("cwd")} | ${entry.optString("command")}"
            }.getOrNull()
        }.asReversed()
    }

    private fun recordAudit(context: Context, command: TermuxBuildCommandPolicy.Command, exitCode: Int, durationMs: Long) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = runCatching { org.json.JSONArray(prefs.getString(PREF_AUDIT_LOG, "[]")) }.getOrNull()
            ?: org.json.JSONArray()
        val newArray = org.json.JSONArray()
        val start = (current.length() - MAX_AUDIT_ENTRIES + 1).coerceAtLeast(0)
        for (index in start until current.length()) {
            newArray.put(current.getJSONObject(index))
        }
        val rawCommand = when (command) {
            TermuxBuildCommandPolicy.Command.Doctor -> "doctor"
            TermuxBuildCommandPolicy.Command.Bootstrap -> "bootstrap"
            is TermuxBuildCommandPolicy.Command.Build -> "build ${command.projectId}"
            is TermuxBuildCommandPolicy.Command.Cancel -> "cancel ${command.buildId}"
            is TermuxBuildCommandPolicy.Command.Shell -> command.command
        }
        val safeCommand = rawCommand
            .replace(Regex("(?i)(authorization\\s*:\\s*bearer\\s+)[^\\s]+"), "$1[REDACTED]")
            .replace(Regex("(?i)(token|password|passwd|secret|api[_-]?key)(\\s*[=:]\\s*)[^\\s]+"), "$1$2[REDACTED]")
            .take(180)
        val cwd = if (command is TermuxBuildCommandPolicy.Command.Shell) command.workingDirectory else "~/"
        newArray.put(
            org.json.JSONObject()
                .put("time", System.currentTimeMillis())
                .put("exit", exitCode)
                .put("durationMs", durationMs.coerceAtLeast(0))
                .put("cwd", cwd.take(100))
                .put("command", safeCommand)
        )
        prefs.edit().putString(PREF_AUDIT_LOG, newArray.toString()).apply()
    }

    private val pending = ConcurrentHashMap<String, CompletableDeferred<TermuxBuildResult>>()

    sealed interface Availability {
        data object Ready : Availability
        data object TermuxMissing : Availability
        data object PermissionMissing : Availability
    }

    fun availability(context: Context): Availability {
        val installed = runCatching {
            context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        }.isSuccess
        if (!installed) return Availability.TermuxMissing
        if (ContextCompat.checkSelfPermission(context, RUN_COMMAND_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            return Availability.PermissionMissing
        }
        return Availability.Ready
    }

    suspend fun execute(
        context: Context,
        command: TermuxBuildCommandPolicy.Command,
        timeoutMs: Long = 20 * 60 * 1000L
    ): TermuxBuildResult {
        if (command is TermuxBuildCommandPolicy.Command.Shell && !isFullAccessEnabled(context)) {
            return TermuxBuildResult(-1, "", "", "Полный доступ к Termux отключён в настройках MegaAgent.")
        }
        when (availability(context)) {
            Availability.TermuxMissing -> return TermuxBuildResult(-1, "", "", "Termux не установлен.")
            Availability.PermissionMissing -> return TermuxBuildResult(
                -1, "", "", "Не выдано разрешение Android на запуск команд в Termux."
            )
            Availability.Ready -> Unit
        }
        val arguments = TermuxBuildCommandPolicy.arguments(command)
            ?: return TermuxBuildResult(-1, "", "", "Недопустимый идентификатор проекта или сборки.")
        val startedAt = System.currentTimeMillis()
        var auditExitCode = -1
        val callbackId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<TermuxBuildResult>()
        pending[callbackId] = deferred
        val callbackIntent = Intent(context, TermuxBuildResultReceiver::class.java)
            .putExtra(CALLBACK_ID, callbackId)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestIds.incrementAndGet(),
            callbackIntent,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE
        )
        val intent = Intent(ACTION_RUN_COMMAND).apply {
            setClassName(TERMUX_PACKAGE, RUN_SERVICE)
            putExtra(EXTRA_COMMAND_PATH, TermuxBuildCommandPolicy.executablePath(command))
            putExtra(EXTRA_ARGUMENTS, arguments)
            putExtra(EXTRA_WORKDIR, TermuxBuildCommandPolicy.workingDirectory(command))
            putExtra(EXTRA_BACKGROUND, true)
            putExtra(EXTRA_COMMAND_LABEL, if (command is TermuxBuildCommandPolicy.Command.Shell) "MegaAgent full Termux shell" else "MegaAgent Android build")
            putExtra(EXTRA_COMMAND_DESCRIPTION, if (command is TermuxBuildCommandPolicy.Command.Shell) "Выполняется команда Bash с включённым полным доступом Termux." else "Выполняется фиксированная команда локального сборщика MegaAgent.")
            putExtra(EXTRA_PENDING_INTENT, pendingIntent)
        }
        try {
            context.startService(intent)
            val result = withTimeout(timeoutMs) { deferred.await() }
            auditExitCode = result.exitCode
            return result
        } catch (failure: SecurityException) {
            return TermuxBuildResult(-1, "", "", "Termux отклонил запуск. Проверьте RUN_COMMAND и allow-external-apps.")
        } finally {
            pending.remove(callbackId)
            pendingIntent.cancel()
            runCatching { recordAudit(context, command, auditExitCode, System.currentTimeMillis() - startedAt) }
        }
    }

    internal fun deliver(intent: Intent?) {
        val callbackId = intent?.getStringExtra(CALLBACK_ID) ?: return
        val bundle = intent.getBundleExtra(EXTRA_PLUGIN_RESULT_BUNDLE)
        val result = if (bundle == null) {
            TermuxBuildResult(-1, "", "", "Termux вернул пустой результат выполнения.")
        } else {
            val hostErr = bundle.getInt(RESULT_ERR, 0)
            val hostMessage = bundle.getString(RESULT_ERRMSG).orEmpty().take(OUTPUT_LIMIT)
            TermuxBuildResult(
                exitCode = bundle.getInt(RESULT_EXIT_CODE, -1),
                stdout = bundle.getString(RESULT_STDOUT).orEmpty().take(OUTPUT_LIMIT),
                stderr = bundle.getString(RESULT_STDERR).orEmpty().take(OUTPUT_LIMIT),
                hostError = if (hostErr != 0 || hostMessage.isNotBlank()) {
                    hostMessage.ifBlank { "Ошибка Termux host: $hostErr" }
                } else null
            )
        }
        pending.remove(callbackId)?.complete(result)
    }
}

class TermuxBuildResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TermuxBuildBridge.deliver(intent)
    }
}
}HOME/.megaagent/bin/megaagent-build"; if [ -f "${'
        if (command.length > TermuxBuildCommandPolicy.MAX_SHELL_COMMAND_LENGTH) {
            return TermuxBuildResult(-1, "", "", "Скрипт локального сборщика превышает лимит безопасной передачи.")
        }
        return execute(
            context,
            TermuxBuildCommandPolicy.Command.Shell(command),
            timeoutMs = 60_000L
        )
    }

    fun auditLog(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_AUDIT_LOG, "[]") ?: "[]"
        val array = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            runCatching {
                val entry = array.getJSONObject(index)
                val timestamp = java.time.Instant.ofEpochMilli(entry.optLong("time")).toString()
                "$timestamp | exit=${entry.optInt("exit", -1)} | ${entry.optLong("durationMs")}ms | ${entry.optString("cwd")} | ${entry.optString("command")}"
            }.getOrNull()
        }.asReversed()
    }

    private fun recordAudit(context: Context, command: TermuxBuildCommandPolicy.Command, exitCode: Int, durationMs: Long) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = runCatching { org.json.JSONArray(prefs.getString(PREF_AUDIT_LOG, "[]")) }.getOrNull()
            ?: org.json.JSONArray()
        val newArray = org.json.JSONArray()
        val start = (current.length() - MAX_AUDIT_ENTRIES + 1).coerceAtLeast(0)
        for (index in start until current.length()) {
            newArray.put(current.getJSONObject(index))
        }
        val rawCommand = when (command) {
            TermuxBuildCommandPolicy.Command.Doctor -> "doctor"
            TermuxBuildCommandPolicy.Command.Bootstrap -> "bootstrap"
            is TermuxBuildCommandPolicy.Command.Build -> "build ${command.projectId}"
            is TermuxBuildCommandPolicy.Command.Cancel -> "cancel ${command.buildId}"
            is TermuxBuildCommandPolicy.Command.Shell -> command.command
        }
        val safeCommand = rawCommand
            .replace(Regex("(?i)(authorization\\s*:\\s*bearer\\s+)[^\\s]+"), "$1[REDACTED]")
            .replace(Regex("(?i)(token|password|passwd|secret|api[_-]?key)(\\s*[=:]\\s*)[^\\s]+"), "$1$2[REDACTED]")
            .take(180)
        val cwd = if (command is TermuxBuildCommandPolicy.Command.Shell) command.workingDirectory else "~/"
        newArray.put(
            org.json.JSONObject()
                .put("time", System.currentTimeMillis())
                .put("exit", exitCode)
                .put("durationMs", durationMs.coerceAtLeast(0))
                .put("cwd", cwd.take(100))
                .put("command", safeCommand)
        )
        prefs.edit().putString(PREF_AUDIT_LOG, newArray.toString()).apply()
    }

    private val pending = ConcurrentHashMap<String, CompletableDeferred<TermuxBuildResult>>()

    sealed interface Availability {
        data object Ready : Availability
        data object TermuxMissing : Availability
        data object PermissionMissing : Availability
    }

    fun availability(context: Context): Availability {
        val installed = runCatching {
            context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        }.isSuccess
        if (!installed) return Availability.TermuxMissing
        if (ContextCompat.checkSelfPermission(context, RUN_COMMAND_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            return Availability.PermissionMissing
        }
        return Availability.Ready
    }

    suspend fun execute(
        context: Context,
        command: TermuxBuildCommandPolicy.Command,
        timeoutMs: Long = 20 * 60 * 1000L
    ): TermuxBuildResult {
        if (command is TermuxBuildCommandPolicy.Command.Shell && !isFullAccessEnabled(context)) {
            return TermuxBuildResult(-1, "", "", "Полный доступ к Termux отключён в настройках MegaAgent.")
        }
        when (availability(context)) {
            Availability.TermuxMissing -> return TermuxBuildResult(-1, "", "", "Termux не установлен.")
            Availability.PermissionMissing -> return TermuxBuildResult(
                -1, "", "", "Не выдано разрешение Android на запуск команд в Termux."
            )
            Availability.Ready -> Unit
        }
        val arguments = TermuxBuildCommandPolicy.arguments(command)
            ?: return TermuxBuildResult(-1, "", "", "Недопустимый идентификатор проекта или сборки.")
        val startedAt = System.currentTimeMillis()
        var auditExitCode = -1
        val callbackId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<TermuxBuildResult>()
        pending[callbackId] = deferred
        val callbackIntent = Intent(context, TermuxBuildResultReceiver::class.java)
            .putExtra(CALLBACK_ID, callbackId)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestIds.incrementAndGet(),
            callbackIntent,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE
        )
        val intent = Intent(ACTION_RUN_COMMAND).apply {
            setClassName(TERMUX_PACKAGE, RUN_SERVICE)
            putExtra(EXTRA_COMMAND_PATH, TermuxBuildCommandPolicy.executablePath(command))
            putExtra(EXTRA_ARGUMENTS, arguments)
            putExtra(EXTRA_WORKDIR, TermuxBuildCommandPolicy.workingDirectory(command))
            putExtra(EXTRA_BACKGROUND, true)
            putExtra(EXTRA_COMMAND_LABEL, if (command is TermuxBuildCommandPolicy.Command.Shell) "MegaAgent full Termux shell" else "MegaAgent Android build")
            putExtra(EXTRA_COMMAND_DESCRIPTION, if (command is TermuxBuildCommandPolicy.Command.Shell) "Выполняется команда Bash с включённым полным доступом Termux." else "Выполняется фиксированная команда локального сборщика MegaAgent.")
            putExtra(EXTRA_PENDING_INTENT, pendingIntent)
        }
        try {
            context.startService(intent)
            val result = withTimeout(timeoutMs) { deferred.await() }
            auditExitCode = result.exitCode
            return result
        } catch (failure: SecurityException) {
            return TermuxBuildResult(-1, "", "", "Termux отклонил запуск. Проверьте RUN_COMMAND и allow-external-apps.")
        } finally {
            pending.remove(callbackId)
            pendingIntent.cancel()
            runCatching { recordAudit(context, command, auditExitCode, System.currentTimeMillis() - startedAt) }
        }
    }

    internal fun deliver(intent: Intent?) {
        val callbackId = intent?.getStringExtra(CALLBACK_ID) ?: return
        val bundle = intent.getBundleExtra(EXTRA_PLUGIN_RESULT_BUNDLE)
        val result = if (bundle == null) {
            TermuxBuildResult(-1, "", "", "Termux вернул пустой результат выполнения.")
        } else {
            val hostErr = bundle.getInt(RESULT_ERR, 0)
            val hostMessage = bundle.getString(RESULT_ERRMSG).orEmpty().take(OUTPUT_LIMIT)
            TermuxBuildResult(
                exitCode = bundle.getInt(RESULT_EXIT_CODE, -1),
                stdout = bundle.getString(RESULT_STDOUT).orEmpty().take(OUTPUT_LIMIT),
                stderr = bundle.getString(RESULT_STDERR).orEmpty().take(OUTPUT_LIMIT),
                hostError = if (hostErr != 0 || hostMessage.isNotBlank()) {
                    hostMessage.ifBlank { "Ошибка Termux host: $hostErr" }
                } else null
            )
        }
        pending.remove(callbackId)?.complete(result)
    }
}

class TermuxBuildResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TermuxBuildBridge.deliver(intent)
    }
}
}runner" ]; then cp -p "${'
        if (command.length > TermuxBuildCommandPolicy.MAX_SHELL_COMMAND_LENGTH) {
            return TermuxBuildResult(-1, "", "", "Скрипт локального сборщика превышает лимит безопасной передачи.")
        }
        return execute(
            context,
            TermuxBuildCommandPolicy.Command.Shell(command),
            timeoutMs = 60_000L
        )
    }

    fun auditLog(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_AUDIT_LOG, "[]") ?: "[]"
        val array = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            runCatching {
                val entry = array.getJSONObject(index)
                val timestamp = java.time.Instant.ofEpochMilli(entry.optLong("time")).toString()
                "$timestamp | exit=${entry.optInt("exit", -1)} | ${entry.optLong("durationMs")}ms | ${entry.optString("cwd")} | ${entry.optString("command")}"
            }.getOrNull()
        }.asReversed()
    }

    private fun recordAudit(context: Context, command: TermuxBuildCommandPolicy.Command, exitCode: Int, durationMs: Long) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = runCatching { org.json.JSONArray(prefs.getString(PREF_AUDIT_LOG, "[]")) }.getOrNull()
            ?: org.json.JSONArray()
        val newArray = org.json.JSONArray()
        val start = (current.length() - MAX_AUDIT_ENTRIES + 1).coerceAtLeast(0)
        for (index in start until current.length()) {
            newArray.put(current.getJSONObject(index))
        }
        val rawCommand = when (command) {
            TermuxBuildCommandPolicy.Command.Doctor -> "doctor"
            TermuxBuildCommandPolicy.Command.Bootstrap -> "bootstrap"
            is TermuxBuildCommandPolicy.Command.Build -> "build ${command.projectId}"
            is TermuxBuildCommandPolicy.Command.Cancel -> "cancel ${command.buildId}"
            is TermuxBuildCommandPolicy.Command.Shell -> command.command
        }
        val safeCommand = rawCommand
            .replace(Regex("(?i)(authorization\\s*:\\s*bearer\\s+)[^\\s]+"), "$1[REDACTED]")
            .replace(Regex("(?i)(token|password|passwd|secret|api[_-]?key)(\\s*[=:]\\s*)[^\\s]+"), "$1$2[REDACTED]")
            .take(180)
        val cwd = if (command is TermuxBuildCommandPolicy.Command.Shell) command.workingDirectory else "~/"
        newArray.put(
            org.json.JSONObject()
                .put("time", System.currentTimeMillis())
                .put("exit", exitCode)
                .put("durationMs", durationMs.coerceAtLeast(0))
                .put("cwd", cwd.take(100))
                .put("command", safeCommand)
        )
        prefs.edit().putString(PREF_AUDIT_LOG, newArray.toString()).apply()
    }

    private val pending = ConcurrentHashMap<String, CompletableDeferred<TermuxBuildResult>>()

    sealed interface Availability {
        data object Ready : Availability
        data object TermuxMissing : Availability
        data object PermissionMissing : Availability
    }

    fun availability(context: Context): Availability {
        val installed = runCatching {
            context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        }.isSuccess
        if (!installed) return Availability.TermuxMissing
        if (ContextCompat.checkSelfPermission(context, RUN_COMMAND_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            return Availability.PermissionMissing
        }
        return Availability.Ready
    }

    suspend fun execute(
        context: Context,
        command: TermuxBuildCommandPolicy.Command,
        timeoutMs: Long = 20 * 60 * 1000L
    ): TermuxBuildResult {
        if (command is TermuxBuildCommandPolicy.Command.Shell && !isFullAccessEnabled(context)) {
            return TermuxBuildResult(-1, "", "", "Полный доступ к Termux отключён в настройках MegaAgent.")
        }
        when (availability(context)) {
            Availability.TermuxMissing -> return TermuxBuildResult(-1, "", "", "Termux не установлен.")
            Availability.PermissionMissing -> return TermuxBuildResult(
                -1, "", "", "Не выдано разрешение Android на запуск команд в Termux."
            )
            Availability.Ready -> Unit
        }
        val arguments = TermuxBuildCommandPolicy.arguments(command)
            ?: return TermuxBuildResult(-1, "", "", "Недопустимый идентификатор проекта или сборки.")
        val startedAt = System.currentTimeMillis()
        var auditExitCode = -1
        val callbackId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<TermuxBuildResult>()
        pending[callbackId] = deferred
        val callbackIntent = Intent(context, TermuxBuildResultReceiver::class.java)
            .putExtra(CALLBACK_ID, callbackId)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestIds.incrementAndGet(),
            callbackIntent,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE
        )
        val intent = Intent(ACTION_RUN_COMMAND).apply {
            setClassName(TERMUX_PACKAGE, RUN_SERVICE)
            putExtra(EXTRA_COMMAND_PATH, TermuxBuildCommandPolicy.executablePath(command))
            putExtra(EXTRA_ARGUMENTS, arguments)
            putExtra(EXTRA_WORKDIR, TermuxBuildCommandPolicy.workingDirectory(command))
            putExtra(EXTRA_BACKGROUND, true)
            putExtra(EXTRA_COMMAND_LABEL, if (command is TermuxBuildCommandPolicy.Command.Shell) "MegaAgent full Termux shell" else "MegaAgent Android build")
            putExtra(EXTRA_COMMAND_DESCRIPTION, if (command is TermuxBuildCommandPolicy.Command.Shell) "Выполняется команда Bash с включённым полным доступом Termux." else "Выполняется фиксированная команда локального сборщика MegaAgent.")
            putExtra(EXTRA_PENDING_INTENT, pendingIntent)
        }
        try {
            context.startService(intent)
            val result = withTimeout(timeoutMs) { deferred.await() }
            auditExitCode = result.exitCode
            return result
        } catch (failure: SecurityException) {
            return TermuxBuildResult(-1, "", "", "Termux отклонил запуск. Проверьте RUN_COMMAND и allow-external-apps.")
        } finally {
            pending.remove(callbackId)
            pendingIntent.cancel()
            runCatching { recordAudit(context, command, auditExitCode, System.currentTimeMillis() - startedAt) }
        }
    }

    internal fun deliver(intent: Intent?) {
        val callbackId = intent?.getStringExtra(CALLBACK_ID) ?: return
        val bundle = intent.getBundleExtra(EXTRA_PLUGIN_RESULT_BUNDLE)
        val result = if (bundle == null) {
            TermuxBuildResult(-1, "", "", "Termux вернул пустой результат выполнения.")
        } else {
            val hostErr = bundle.getInt(RESULT_ERR, 0)
            val hostMessage = bundle.getString(RESULT_ERRMSG).orEmpty().take(OUTPUT_LIMIT)
            TermuxBuildResult(
                exitCode = bundle.getInt(RESULT_EXIT_CODE, -1),
                stdout = bundle.getString(RESULT_STDOUT).orEmpty().take(OUTPUT_LIMIT),
                stderr = bundle.getString(RESULT_STDERR).orEmpty().take(OUTPUT_LIMIT),
                hostError = if (hostErr != 0 || hostMessage.isNotBlank()) {
                    hostMessage.ifBlank { "Ошибка Termux host: $hostErr" }
                } else null
            )
        }
        pending.remove(callbackId)?.complete(result)
    }
}

class TermuxBuildResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TermuxBuildBridge.deliver(intent)
    }
}
}runner" "${'
        if (command.length > TermuxBuildCommandPolicy.MAX_SHELL_COMMAND_LENGTH) {
            return TermuxBuildResult(-1, "", "", "Скрипт локального сборщика превышает лимит безопасной передачи.")
        }
        return execute(
            context,
            TermuxBuildCommandPolicy.Command.Shell(command),
            timeoutMs = 60_000L
        )
    }

    fun auditLog(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_AUDIT_LOG, "[]") ?: "[]"
        val array = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            runCatching {
                val entry = array.getJSONObject(index)
                val timestamp = java.time.Instant.ofEpochMilli(entry.optLong("time")).toString()
                "$timestamp | exit=${entry.optInt("exit", -1)} | ${entry.optLong("durationMs")}ms | ${entry.optString("cwd")} | ${entry.optString("command")}"
            }.getOrNull()
        }.asReversed()
    }

    private fun recordAudit(context: Context, command: TermuxBuildCommandPolicy.Command, exitCode: Int, durationMs: Long) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = runCatching { org.json.JSONArray(prefs.getString(PREF_AUDIT_LOG, "[]")) }.getOrNull()
            ?: org.json.JSONArray()
        val newArray = org.json.JSONArray()
        val start = (current.length() - MAX_AUDIT_ENTRIES + 1).coerceAtLeast(0)
        for (index in start until current.length()) {
            newArray.put(current.getJSONObject(index))
        }
        val rawCommand = when (command) {
            TermuxBuildCommandPolicy.Command.Doctor -> "doctor"
            TermuxBuildCommandPolicy.Command.Bootstrap -> "bootstrap"
            is TermuxBuildCommandPolicy.Command.Build -> "build ${command.projectId}"
            is TermuxBuildCommandPolicy.Command.Cancel -> "cancel ${command.buildId}"
            is TermuxBuildCommandPolicy.Command.Shell -> command.command
        }
        val safeCommand = rawCommand
            .replace(Regex("(?i)(authorization\\s*:\\s*bearer\\s+)[^\\s]+"), "$1[REDACTED]")
            .replace(Regex("(?i)(token|password|passwd|secret|api[_-]?key)(\\s*[=:]\\s*)[^\\s]+"), "$1$2[REDACTED]")
            .take(180)
        val cwd = if (command is TermuxBuildCommandPolicy.Command.Shell) command.workingDirectory else "~/"
        newArray.put(
            org.json.JSONObject()
                .put("time", System.currentTimeMillis())
                .put("exit", exitCode)
                .put("durationMs", durationMs.coerceAtLeast(0))
                .put("cwd", cwd.take(100))
                .put("command", safeCommand)
        )
        prefs.edit().putString(PREF_AUDIT_LOG, newArray.toString()).apply()
    }

    private val pending = ConcurrentHashMap<String, CompletableDeferred<TermuxBuildResult>>()

    sealed interface Availability {
        data object Ready : Availability
        data object TermuxMissing : Availability
        data object PermissionMissing : Availability
    }

    fun availability(context: Context): Availability {
        val installed = runCatching {
            context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        }.isSuccess
        if (!installed) return Availability.TermuxMissing
        if (ContextCompat.checkSelfPermission(context, RUN_COMMAND_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            return Availability.PermissionMissing
        }
        return Availability.Ready
    }

    suspend fun execute(
        context: Context,
        command: TermuxBuildCommandPolicy.Command,
        timeoutMs: Long = 20 * 60 * 1000L
    ): TermuxBuildResult {
        if (command is TermuxBuildCommandPolicy.Command.Shell && !isFullAccessEnabled(context)) {
            return TermuxBuildResult(-1, "", "", "Полный доступ к Termux отключён в настройках MegaAgent.")
        }
        when (availability(context)) {
            Availability.TermuxMissing -> return TermuxBuildResult(-1, "", "", "Termux не установлен.")
            Availability.PermissionMissing -> return TermuxBuildResult(
                -1, "", "", "Не выдано разрешение Android на запуск команд в Termux."
            )
            Availability.Ready -> Unit
        }
        val arguments = TermuxBuildCommandPolicy.arguments(command)
            ?: return TermuxBuildResult(-1, "", "", "Недопустимый идентификатор проекта или сборки.")
        val startedAt = System.currentTimeMillis()
        var auditExitCode = -1
        val callbackId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<TermuxBuildResult>()
        pending[callbackId] = deferred
        val callbackIntent = Intent(context, TermuxBuildResultReceiver::class.java)
            .putExtra(CALLBACK_ID, callbackId)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestIds.incrementAndGet(),
            callbackIntent,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE
        )
        val intent = Intent(ACTION_RUN_COMMAND).apply {
            setClassName(TERMUX_PACKAGE, RUN_SERVICE)
            putExtra(EXTRA_COMMAND_PATH, TermuxBuildCommandPolicy.executablePath(command))
            putExtra(EXTRA_ARGUMENTS, arguments)
            putExtra(EXTRA_WORKDIR, TermuxBuildCommandPolicy.workingDirectory(command))
            putExtra(EXTRA_BACKGROUND, true)
            putExtra(EXTRA_COMMAND_LABEL, if (command is TermuxBuildCommandPolicy.Command.Shell) "MegaAgent full Termux shell" else "MegaAgent Android build")
            putExtra(EXTRA_COMMAND_DESCRIPTION, if (command is TermuxBuildCommandPolicy.Command.Shell) "Выполняется команда Bash с включённым полным доступом Termux." else "Выполняется фиксированная команда локального сборщика MegaAgent.")
            putExtra(EXTRA_PENDING_INTENT, pendingIntent)
        }
        try {
            context.startService(intent)
            val result = withTimeout(timeoutMs) { deferred.await() }
            auditExitCode = result.exitCode
            return result
        } catch (failure: SecurityException) {
            return TermuxBuildResult(-1, "", "", "Termux отклонил запуск. Проверьте RUN_COMMAND и allow-external-apps.")
        } finally {
            pending.remove(callbackId)
            pendingIntent.cancel()
            runCatching { recordAudit(context, command, auditExitCode, System.currentTimeMillis() - startedAt) }
        }
    }

    internal fun deliver(intent: Intent?) {
        val callbackId = intent?.getStringExtra(CALLBACK_ID) ?: return
        val bundle = intent.getBundleExtra(EXTRA_PLUGIN_RESULT_BUNDLE)
        val result = if (bundle == null) {
            TermuxBuildResult(-1, "", "", "Termux вернул пустой результат выполнения.")
        } else {
            val hostErr = bundle.getInt(RESULT_ERR, 0)
            val hostMessage = bundle.getString(RESULT_ERRMSG).orEmpty().take(OUTPUT_LIMIT)
            TermuxBuildResult(
                exitCode = bundle.getInt(RESULT_EXIT_CODE, -1),
                stdout = bundle.getString(RESULT_STDOUT).orEmpty().take(OUTPUT_LIMIT),
                stderr = bundle.getString(RESULT_STDERR).orEmpty().take(OUTPUT_LIMIT),
                hostError = if (hostErr != 0 || hostMessage.isNotBlank()) {
                    hostMessage.ifBlank { "Ошибка Termux host: $hostErr" }
                } else null
            )
        }
        pending.remove(callbackId)?.complete(result)
    }
}

class TermuxBuildResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TermuxBuildBridge.deliver(intent)
    }
}
}runner.bak"; fi; printf '%s' '$encoded' | base64 -d | gzip -dc > "${'
        if (command.length > TermuxBuildCommandPolicy.MAX_SHELL_COMMAND_LENGTH) {
            return TermuxBuildResult(-1, "", "", "Скрипт локального сборщика превышает лимит безопасной передачи.")
        }
        return execute(
            context,
            TermuxBuildCommandPolicy.Command.Shell(command),
            timeoutMs = 60_000L
        )
    }

    fun auditLog(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_AUDIT_LOG, "[]") ?: "[]"
        val array = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            runCatching {
                val entry = array.getJSONObject(index)
                val timestamp = java.time.Instant.ofEpochMilli(entry.optLong("time")).toString()
                "$timestamp | exit=${entry.optInt("exit", -1)} | ${entry.optLong("durationMs")}ms | ${entry.optString("cwd")} | ${entry.optString("command")}"
            }.getOrNull()
        }.asReversed()
    }

    private fun recordAudit(context: Context, command: TermuxBuildCommandPolicy.Command, exitCode: Int, durationMs: Long) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = runCatching { org.json.JSONArray(prefs.getString(PREF_AUDIT_LOG, "[]")) }.getOrNull()
            ?: org.json.JSONArray()
        val newArray = org.json.JSONArray()
        val start = (current.length() - MAX_AUDIT_ENTRIES + 1).coerceAtLeast(0)
        for (index in start until current.length()) {
            newArray.put(current.getJSONObject(index))
        }
        val rawCommand = when (command) {
            TermuxBuildCommandPolicy.Command.Doctor -> "doctor"
            TermuxBuildCommandPolicy.Command.Bootstrap -> "bootstrap"
            is TermuxBuildCommandPolicy.Command.Build -> "build ${command.projectId}"
            is TermuxBuildCommandPolicy.Command.Cancel -> "cancel ${command.buildId}"
            is TermuxBuildCommandPolicy.Command.Shell -> command.command
        }
        val safeCommand = rawCommand
            .replace(Regex("(?i)(authorization\\s*:\\s*bearer\\s+)[^\\s]+"), "$1[REDACTED]")
            .replace(Regex("(?i)(token|password|passwd|secret|api[_-]?key)(\\s*[=:]\\s*)[^\\s]+"), "$1$2[REDACTED]")
            .take(180)
        val cwd = if (command is TermuxBuildCommandPolicy.Command.Shell) command.workingDirectory else "~/"
        newArray.put(
            org.json.JSONObject()
                .put("time", System.currentTimeMillis())
                .put("exit", exitCode)
                .put("durationMs", durationMs.coerceAtLeast(0))
                .put("cwd", cwd.take(100))
                .put("command", safeCommand)
        )
        prefs.edit().putString(PREF_AUDIT_LOG, newArray.toString()).apply()
    }

    private val pending = ConcurrentHashMap<String, CompletableDeferred<TermuxBuildResult>>()

    sealed interface Availability {
        data object Ready : Availability
        data object TermuxMissing : Availability
        data object PermissionMissing : Availability
    }

    fun availability(context: Context): Availability {
        val installed = runCatching {
            context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        }.isSuccess
        if (!installed) return Availability.TermuxMissing
        if (ContextCompat.checkSelfPermission(context, RUN_COMMAND_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            return Availability.PermissionMissing
        }
        return Availability.Ready
    }

    suspend fun execute(
        context: Context,
        command: TermuxBuildCommandPolicy.Command,
        timeoutMs: Long = 20 * 60 * 1000L
    ): TermuxBuildResult {
        if (command is TermuxBuildCommandPolicy.Command.Shell && !isFullAccessEnabled(context)) {
            return TermuxBuildResult(-1, "", "", "Полный доступ к Termux отключён в настройках MegaAgent.")
        }
        when (availability(context)) {
            Availability.TermuxMissing -> return TermuxBuildResult(-1, "", "", "Termux не установлен.")
            Availability.PermissionMissing -> return TermuxBuildResult(
                -1, "", "", "Не выдано разрешение Android на запуск команд в Termux."
            )
            Availability.Ready -> Unit
        }
        val arguments = TermuxBuildCommandPolicy.arguments(command)
            ?: return TermuxBuildResult(-1, "", "", "Недопустимый идентификатор проекта или сборки.")
        val startedAt = System.currentTimeMillis()
        var auditExitCode = -1
        val callbackId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<TermuxBuildResult>()
        pending[callbackId] = deferred
        val callbackIntent = Intent(context, TermuxBuildResultReceiver::class.java)
            .putExtra(CALLBACK_ID, callbackId)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestIds.incrementAndGet(),
            callbackIntent,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE
        )
        val intent = Intent(ACTION_RUN_COMMAND).apply {
            setClassName(TERMUX_PACKAGE, RUN_SERVICE)
            putExtra(EXTRA_COMMAND_PATH, TermuxBuildCommandPolicy.executablePath(command))
            putExtra(EXTRA_ARGUMENTS, arguments)
            putExtra(EXTRA_WORKDIR, TermuxBuildCommandPolicy.workingDirectory(command))
            putExtra(EXTRA_BACKGROUND, true)
            putExtra(EXTRA_COMMAND_LABEL, if (command is TermuxBuildCommandPolicy.Command.Shell) "MegaAgent full Termux shell" else "MegaAgent Android build")
            putExtra(EXTRA_COMMAND_DESCRIPTION, if (command is TermuxBuildCommandPolicy.Command.Shell) "Выполняется команда Bash с включённым полным доступом Termux." else "Выполняется фиксированная команда локального сборщика MegaAgent.")
            putExtra(EXTRA_PENDING_INTENT, pendingIntent)
        }
        try {
            context.startService(intent)
            val result = withTimeout(timeoutMs) { deferred.await() }
            auditExitCode = result.exitCode
            return result
        } catch (failure: SecurityException) {
            return TermuxBuildResult(-1, "", "", "Termux отклонил запуск. Проверьте RUN_COMMAND и allow-external-apps.")
        } finally {
            pending.remove(callbackId)
            pendingIntent.cancel()
            runCatching { recordAudit(context, command, auditExitCode, System.currentTimeMillis() - startedAt) }
        }
    }

    internal fun deliver(intent: Intent?) {
        val callbackId = intent?.getStringExtra(CALLBACK_ID) ?: return
        val bundle = intent.getBundleExtra(EXTRA_PLUGIN_RESULT_BUNDLE)
        val result = if (bundle == null) {
            TermuxBuildResult(-1, "", "", "Termux вернул пустой результат выполнения.")
        } else {
            val hostErr = bundle.getInt(RESULT_ERR, 0)
            val hostMessage = bundle.getString(RESULT_ERRMSG).orEmpty().take(OUTPUT_LIMIT)
            TermuxBuildResult(
                exitCode = bundle.getInt(RESULT_EXIT_CODE, -1),
                stdout = bundle.getString(RESULT_STDOUT).orEmpty().take(OUTPUT_LIMIT),
                stderr = bundle.getString(RESULT_STDERR).orEmpty().take(OUTPUT_LIMIT),
                hostError = if (hostErr != 0 || hostMessage.isNotBlank()) {
                    hostMessage.ifBlank { "Ошибка Termux host: $hostErr" }
                } else null
            )
        }
        pending.remove(callbackId)?.complete(result)
    }
}

class TermuxBuildResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TermuxBuildBridge.deliver(intent)
    }
}
}runner.tmp"; chmod 700 "${'
        if (command.length > TermuxBuildCommandPolicy.MAX_SHELL_COMMAND_LENGTH) {
            return TermuxBuildResult(-1, "", "", "Скрипт локального сборщика превышает лимит безопасной передачи.")
        }
        return execute(
            context,
            TermuxBuildCommandPolicy.Command.Shell(command),
            timeoutMs = 60_000L
        )
    }

    fun auditLog(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_AUDIT_LOG, "[]") ?: "[]"
        val array = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            runCatching {
                val entry = array.getJSONObject(index)
                val timestamp = java.time.Instant.ofEpochMilli(entry.optLong("time")).toString()
                "$timestamp | exit=${entry.optInt("exit", -1)} | ${entry.optLong("durationMs")}ms | ${entry.optString("cwd")} | ${entry.optString("command")}"
            }.getOrNull()
        }.asReversed()
    }

    private fun recordAudit(context: Context, command: TermuxBuildCommandPolicy.Command, exitCode: Int, durationMs: Long) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = runCatching { org.json.JSONArray(prefs.getString(PREF_AUDIT_LOG, "[]")) }.getOrNull()
            ?: org.json.JSONArray()
        val newArray = org.json.JSONArray()
        val start = (current.length() - MAX_AUDIT_ENTRIES + 1).coerceAtLeast(0)
        for (index in start until current.length()) {
            newArray.put(current.getJSONObject(index))
        }
        val rawCommand = when (command) {
            TermuxBuildCommandPolicy.Command.Doctor -> "doctor"
            TermuxBuildCommandPolicy.Command.Bootstrap -> "bootstrap"
            is TermuxBuildCommandPolicy.Command.Build -> "build ${command.projectId}"
            is TermuxBuildCommandPolicy.Command.Cancel -> "cancel ${command.buildId}"
            is TermuxBuildCommandPolicy.Command.Shell -> command.command
        }
        val safeCommand = rawCommand
            .replace(Regex("(?i)(authorization\\s*:\\s*bearer\\s+)[^\\s]+"), "$1[REDACTED]")
            .replace(Regex("(?i)(token|password|passwd|secret|api[_-]?key)(\\s*[=:]\\s*)[^\\s]+"), "$1$2[REDACTED]")
            .take(180)
        val cwd = if (command is TermuxBuildCommandPolicy.Command.Shell) command.workingDirectory else "~/"
        newArray.put(
            org.json.JSONObject()
                .put("time", System.currentTimeMillis())
                .put("exit", exitCode)
                .put("durationMs", durationMs.coerceAtLeast(0))
                .put("cwd", cwd.take(100))
                .put("command", safeCommand)
        )
        prefs.edit().putString(PREF_AUDIT_LOG, newArray.toString()).apply()
    }

    private val pending = ConcurrentHashMap<String, CompletableDeferred<TermuxBuildResult>>()

    sealed interface Availability {
        data object Ready : Availability
        data object TermuxMissing : Availability
        data object PermissionMissing : Availability
    }

    fun availability(context: Context): Availability {
        val installed = runCatching {
            context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        }.isSuccess
        if (!installed) return Availability.TermuxMissing
        if (ContextCompat.checkSelfPermission(context, RUN_COMMAND_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            return Availability.PermissionMissing
        }
        return Availability.Ready
    }

    suspend fun execute(
        context: Context,
        command: TermuxBuildCommandPolicy.Command,
        timeoutMs: Long = 20 * 60 * 1000L
    ): TermuxBuildResult {
        if (command is TermuxBuildCommandPolicy.Command.Shell && !isFullAccessEnabled(context)) {
            return TermuxBuildResult(-1, "", "", "Полный доступ к Termux отключён в настройках MegaAgent.")
        }
        when (availability(context)) {
            Availability.TermuxMissing -> return TermuxBuildResult(-1, "", "", "Termux не установлен.")
            Availability.PermissionMissing -> return TermuxBuildResult(
                -1, "", "", "Не выдано разрешение Android на запуск команд в Termux."
            )
            Availability.Ready -> Unit
        }
        val arguments = TermuxBuildCommandPolicy.arguments(command)
            ?: return TermuxBuildResult(-1, "", "", "Недопустимый идентификатор проекта или сборки.")
        val startedAt = System.currentTimeMillis()
        var auditExitCode = -1
        val callbackId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<TermuxBuildResult>()
        pending[callbackId] = deferred
        val callbackIntent = Intent(context, TermuxBuildResultReceiver::class.java)
            .putExtra(CALLBACK_ID, callbackId)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestIds.incrementAndGet(),
            callbackIntent,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE
        )
        val intent = Intent(ACTION_RUN_COMMAND).apply {
            setClassName(TERMUX_PACKAGE, RUN_SERVICE)
            putExtra(EXTRA_COMMAND_PATH, TermuxBuildCommandPolicy.executablePath(command))
            putExtra(EXTRA_ARGUMENTS, arguments)
            putExtra(EXTRA_WORKDIR, TermuxBuildCommandPolicy.workingDirectory(command))
            putExtra(EXTRA_BACKGROUND, true)
            putExtra(EXTRA_COMMAND_LABEL, if (command is TermuxBuildCommandPolicy.Command.Shell) "MegaAgent full Termux shell" else "MegaAgent Android build")
            putExtra(EXTRA_COMMAND_DESCRIPTION, if (command is TermuxBuildCommandPolicy.Command.Shell) "Выполняется команда Bash с включённым полным доступом Termux." else "Выполняется фиксированная команда локального сборщика MegaAgent.")
            putExtra(EXTRA_PENDING_INTENT, pendingIntent)
        }
        try {
            context.startService(intent)
            val result = withTimeout(timeoutMs) { deferred.await() }
            auditExitCode = result.exitCode
            return result
        } catch (failure: SecurityException) {
            return TermuxBuildResult(-1, "", "", "Termux отклонил запуск. Проверьте RUN_COMMAND и allow-external-apps.")
        } finally {
            pending.remove(callbackId)
            pendingIntent.cancel()
            runCatching { recordAudit(context, command, auditExitCode, System.currentTimeMillis() - startedAt) }
        }
    }

    internal fun deliver(intent: Intent?) {
        val callbackId = intent?.getStringExtra(CALLBACK_ID) ?: return
        val bundle = intent.getBundleExtra(EXTRA_PLUGIN_RESULT_BUNDLE)
        val result = if (bundle == null) {
            TermuxBuildResult(-1, "", "", "Termux вернул пустой результат выполнения.")
        } else {
            val hostErr = bundle.getInt(RESULT_ERR, 0)
            val hostMessage = bundle.getString(RESULT_ERRMSG).orEmpty().take(OUTPUT_LIMIT)
            TermuxBuildResult(
                exitCode = bundle.getInt(RESULT_EXIT_CODE, -1),
                stdout = bundle.getString(RESULT_STDOUT).orEmpty().take(OUTPUT_LIMIT),
                stderr = bundle.getString(RESULT_STDERR).orEmpty().take(OUTPUT_LIMIT),
                hostError = if (hostErr != 0 || hostMessage.isNotBlank()) {
                    hostMessage.ifBlank { "Ошибка Termux host: $hostErr" }
                } else null
            )
        }
        pending.remove(callbackId)?.complete(result)
    }
}

class TermuxBuildResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TermuxBuildBridge.deliver(intent)
    }
}
}runner.tmp"; mv "${'
        if (command.length > TermuxBuildCommandPolicy.MAX_SHELL_COMMAND_LENGTH) {
            return TermuxBuildResult(-1, "", "", "Скрипт локального сборщика превышает лимит безопасной передачи.")
        }
        return execute(
            context,
            TermuxBuildCommandPolicy.Command.Shell(command),
            timeoutMs = 60_000L
        )
    }

    fun auditLog(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_AUDIT_LOG, "[]") ?: "[]"
        val array = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            runCatching {
                val entry = array.getJSONObject(index)
                val timestamp = java.time.Instant.ofEpochMilli(entry.optLong("time")).toString()
                "$timestamp | exit=${entry.optInt("exit", -1)} | ${entry.optLong("durationMs")}ms | ${entry.optString("cwd")} | ${entry.optString("command")}"
            }.getOrNull()
        }.asReversed()
    }

    private fun recordAudit(context: Context, command: TermuxBuildCommandPolicy.Command, exitCode: Int, durationMs: Long) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = runCatching { org.json.JSONArray(prefs.getString(PREF_AUDIT_LOG, "[]")) }.getOrNull()
            ?: org.json.JSONArray()
        val newArray = org.json.JSONArray()
        val start = (current.length() - MAX_AUDIT_ENTRIES + 1).coerceAtLeast(0)
        for (index in start until current.length()) {
            newArray.put(current.getJSONObject(index))
        }
        val rawCommand = when (command) {
            TermuxBuildCommandPolicy.Command.Doctor -> "doctor"
            TermuxBuildCommandPolicy.Command.Bootstrap -> "bootstrap"
            is TermuxBuildCommandPolicy.Command.Build -> "build ${command.projectId}"
            is TermuxBuildCommandPolicy.Command.Cancel -> "cancel ${command.buildId}"
            is TermuxBuildCommandPolicy.Command.Shell -> command.command
        }
        val safeCommand = rawCommand
            .replace(Regex("(?i)(authorization\\s*:\\s*bearer\\s+)[^\\s]+"), "$1[REDACTED]")
            .replace(Regex("(?i)(token|password|passwd|secret|api[_-]?key)(\\s*[=:]\\s*)[^\\s]+"), "$1$2[REDACTED]")
            .take(180)
        val cwd = if (command is TermuxBuildCommandPolicy.Command.Shell) command.workingDirectory else "~/"
        newArray.put(
            org.json.JSONObject()
                .put("time", System.currentTimeMillis())
                .put("exit", exitCode)
                .put("durationMs", durationMs.coerceAtLeast(0))
                .put("cwd", cwd.take(100))
                .put("command", safeCommand)
        )
        prefs.edit().putString(PREF_AUDIT_LOG, newArray.toString()).apply()
    }

    private val pending = ConcurrentHashMap<String, CompletableDeferred<TermuxBuildResult>>()

    sealed interface Availability {
        data object Ready : Availability
        data object TermuxMissing : Availability
        data object PermissionMissing : Availability
    }

    fun availability(context: Context): Availability {
        val installed = runCatching {
            context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        }.isSuccess
        if (!installed) return Availability.TermuxMissing
        if (ContextCompat.checkSelfPermission(context, RUN_COMMAND_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            return Availability.PermissionMissing
        }
        return Availability.Ready
    }

    suspend fun execute(
        context: Context,
        command: TermuxBuildCommandPolicy.Command,
        timeoutMs: Long = 20 * 60 * 1000L
    ): TermuxBuildResult {
        if (command is TermuxBuildCommandPolicy.Command.Shell && !isFullAccessEnabled(context)) {
            return TermuxBuildResult(-1, "", "", "Полный доступ к Termux отключён в настройках MegaAgent.")
        }
        when (availability(context)) {
            Availability.TermuxMissing -> return TermuxBuildResult(-1, "", "", "Termux не установлен.")
            Availability.PermissionMissing -> return TermuxBuildResult(
                -1, "", "", "Не выдано разрешение Android на запуск команд в Termux."
            )
            Availability.Ready -> Unit
        }
        val arguments = TermuxBuildCommandPolicy.arguments(command)
            ?: return TermuxBuildResult(-1, "", "", "Недопустимый идентификатор проекта или сборки.")
        val startedAt = System.currentTimeMillis()
        var auditExitCode = -1
        val callbackId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<TermuxBuildResult>()
        pending[callbackId] = deferred
        val callbackIntent = Intent(context, TermuxBuildResultReceiver::class.java)
            .putExtra(CALLBACK_ID, callbackId)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestIds.incrementAndGet(),
            callbackIntent,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE
        )
        val intent = Intent(ACTION_RUN_COMMAND).apply {
            setClassName(TERMUX_PACKAGE, RUN_SERVICE)
            putExtra(EXTRA_COMMAND_PATH, TermuxBuildCommandPolicy.executablePath(command))
            putExtra(EXTRA_ARGUMENTS, arguments)
            putExtra(EXTRA_WORKDIR, TermuxBuildCommandPolicy.workingDirectory(command))
            putExtra(EXTRA_BACKGROUND, true)
            putExtra(EXTRA_COMMAND_LABEL, if (command is TermuxBuildCommandPolicy.Command.Shell) "MegaAgent full Termux shell" else "MegaAgent Android build")
            putExtra(EXTRA_COMMAND_DESCRIPTION, if (command is TermuxBuildCommandPolicy.Command.Shell) "Выполняется команда Bash с включённым полным доступом Termux." else "Выполняется фиксированная команда локального сборщика MegaAgent.")
            putExtra(EXTRA_PENDING_INTENT, pendingIntent)
        }
        try {
            context.startService(intent)
            val result = withTimeout(timeoutMs) { deferred.await() }
            auditExitCode = result.exitCode
            return result
        } catch (failure: SecurityException) {
            return TermuxBuildResult(-1, "", "", "Termux отклонил запуск. Проверьте RUN_COMMAND и allow-external-apps.")
        } finally {
            pending.remove(callbackId)
            pendingIntent.cancel()
            runCatching { recordAudit(context, command, auditExitCode, System.currentTimeMillis() - startedAt) }
        }
    }

    internal fun deliver(intent: Intent?) {
        val callbackId = intent?.getStringExtra(CALLBACK_ID) ?: return
        val bundle = intent.getBundleExtra(EXTRA_PLUGIN_RESULT_BUNDLE)
        val result = if (bundle == null) {
            TermuxBuildResult(-1, "", "", "Termux вернул пустой результат выполнения.")
        } else {
            val hostErr = bundle.getInt(RESULT_ERR, 0)
            val hostMessage = bundle.getString(RESULT_ERRMSG).orEmpty().take(OUTPUT_LIMIT)
            TermuxBuildResult(
                exitCode = bundle.getInt(RESULT_EXIT_CODE, -1),
                stdout = bundle.getString(RESULT_STDOUT).orEmpty().take(OUTPUT_LIMIT),
                stderr = bundle.getString(RESULT_STDERR).orEmpty().take(OUTPUT_LIMIT),
                hostError = if (hostErr != 0 || hostMessage.isNotBlank()) {
                    hostMessage.ifBlank { "Ошибка Termux host: $hostErr" }
                } else null
            )
        }
        pending.remove(callbackId)?.complete(result)
    }
}

class TermuxBuildResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TermuxBuildBridge.deliver(intent)
    }
}
}runner.tmp" "${'
        if (command.length > TermuxBuildCommandPolicy.MAX_SHELL_COMMAND_LENGTH) {
            return TermuxBuildResult(-1, "", "", "Скрипт локального сборщика превышает лимит безопасной передачи.")
        }
        return execute(
            context,
            TermuxBuildCommandPolicy.Command.Shell(command),
            timeoutMs = 60_000L
        )
    }

    fun auditLog(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_AUDIT_LOG, "[]") ?: "[]"
        val array = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            runCatching {
                val entry = array.getJSONObject(index)
                val timestamp = java.time.Instant.ofEpochMilli(entry.optLong("time")).toString()
                "$timestamp | exit=${entry.optInt("exit", -1)} | ${entry.optLong("durationMs")}ms | ${entry.optString("cwd")} | ${entry.optString("command")}"
            }.getOrNull()
        }.asReversed()
    }

    private fun recordAudit(context: Context, command: TermuxBuildCommandPolicy.Command, exitCode: Int, durationMs: Long) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = runCatching { org.json.JSONArray(prefs.getString(PREF_AUDIT_LOG, "[]")) }.getOrNull()
            ?: org.json.JSONArray()
        val newArray = org.json.JSONArray()
        val start = (current.length() - MAX_AUDIT_ENTRIES + 1).coerceAtLeast(0)
        for (index in start until current.length()) {
            newArray.put(current.getJSONObject(index))
        }
        val rawCommand = when (command) {
            TermuxBuildCommandPolicy.Command.Doctor -> "doctor"
            TermuxBuildCommandPolicy.Command.Bootstrap -> "bootstrap"
            is TermuxBuildCommandPolicy.Command.Build -> "build ${command.projectId}"
            is TermuxBuildCommandPolicy.Command.Cancel -> "cancel ${command.buildId}"
            is TermuxBuildCommandPolicy.Command.Shell -> command.command
        }
        val safeCommand = rawCommand
            .replace(Regex("(?i)(authorization\\s*:\\s*bearer\\s+)[^\\s]+"), "$1[REDACTED]")
            .replace(Regex("(?i)(token|password|passwd|secret|api[_-]?key)(\\s*[=:]\\s*)[^\\s]+"), "$1$2[REDACTED]")
            .take(180)
        val cwd = if (command is TermuxBuildCommandPolicy.Command.Shell) command.workingDirectory else "~/"
        newArray.put(
            org.json.JSONObject()
                .put("time", System.currentTimeMillis())
                .put("exit", exitCode)
                .put("durationMs", durationMs.coerceAtLeast(0))
                .put("cwd", cwd.take(100))
                .put("command", safeCommand)
        )
        prefs.edit().putString(PREF_AUDIT_LOG, newArray.toString()).apply()
    }

    private val pending = ConcurrentHashMap<String, CompletableDeferred<TermuxBuildResult>>()

    sealed interface Availability {
        data object Ready : Availability
        data object TermuxMissing : Availability
        data object PermissionMissing : Availability
    }

    fun availability(context: Context): Availability {
        val installed = runCatching {
            context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        }.isSuccess
        if (!installed) return Availability.TermuxMissing
        if (ContextCompat.checkSelfPermission(context, RUN_COMMAND_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            return Availability.PermissionMissing
        }
        return Availability.Ready
    }

    suspend fun execute(
        context: Context,
        command: TermuxBuildCommandPolicy.Command,
        timeoutMs: Long = 20 * 60 * 1000L
    ): TermuxBuildResult {
        if (command is TermuxBuildCommandPolicy.Command.Shell && !isFullAccessEnabled(context)) {
            return TermuxBuildResult(-1, "", "", "Полный доступ к Termux отключён в настройках MegaAgent.")
        }
        when (availability(context)) {
            Availability.TermuxMissing -> return TermuxBuildResult(-1, "", "", "Termux не установлен.")
            Availability.PermissionMissing -> return TermuxBuildResult(
                -1, "", "", "Не выдано разрешение Android на запуск команд в Termux."
            )
            Availability.Ready -> Unit
        }
        val arguments = TermuxBuildCommandPolicy.arguments(command)
            ?: return TermuxBuildResult(-1, "", "", "Недопустимый идентификатор проекта или сборки.")
        val startedAt = System.currentTimeMillis()
        var auditExitCode = -1
        val callbackId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<TermuxBuildResult>()
        pending[callbackId] = deferred
        val callbackIntent = Intent(context, TermuxBuildResultReceiver::class.java)
            .putExtra(CALLBACK_ID, callbackId)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestIds.incrementAndGet(),
            callbackIntent,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE
        )
        val intent = Intent(ACTION_RUN_COMMAND).apply {
            setClassName(TERMUX_PACKAGE, RUN_SERVICE)
            putExtra(EXTRA_COMMAND_PATH, TermuxBuildCommandPolicy.executablePath(command))
            putExtra(EXTRA_ARGUMENTS, arguments)
            putExtra(EXTRA_WORKDIR, TermuxBuildCommandPolicy.workingDirectory(command))
            putExtra(EXTRA_BACKGROUND, true)
            putExtra(EXTRA_COMMAND_LABEL, if (command is TermuxBuildCommandPolicy.Command.Shell) "MegaAgent full Termux shell" else "MegaAgent Android build")
            putExtra(EXTRA_COMMAND_DESCRIPTION, if (command is TermuxBuildCommandPolicy.Command.Shell) "Выполняется команда Bash с включённым полным доступом Termux." else "Выполняется фиксированная команда локального сборщика MegaAgent.")
            putExtra(EXTRA_PENDING_INTENT, pendingIntent)
        }
        try {
            context.startService(intent)
            val result = withTimeout(timeoutMs) { deferred.await() }
            auditExitCode = result.exitCode
            return result
        } catch (failure: SecurityException) {
            return TermuxBuildResult(-1, "", "", "Termux отклонил запуск. Проверьте RUN_COMMAND и allow-external-apps.")
        } finally {
            pending.remove(callbackId)
            pendingIntent.cancel()
            runCatching { recordAudit(context, command, auditExitCode, System.currentTimeMillis() - startedAt) }
        }
    }

    internal fun deliver(intent: Intent?) {
        val callbackId = intent?.getStringExtra(CALLBACK_ID) ?: return
        val bundle = intent.getBundleExtra(EXTRA_PLUGIN_RESULT_BUNDLE)
        val result = if (bundle == null) {
            TermuxBuildResult(-1, "", "", "Termux вернул пустой результат выполнения.")
        } else {
            val hostErr = bundle.getInt(RESULT_ERR, 0)
            val hostMessage = bundle.getString(RESULT_ERRMSG).orEmpty().take(OUTPUT_LIMIT)
            TermuxBuildResult(
                exitCode = bundle.getInt(RESULT_EXIT_CODE, -1),
                stdout = bundle.getString(RESULT_STDOUT).orEmpty().take(OUTPUT_LIMIT),
                stderr = bundle.getString(RESULT_STDERR).orEmpty().take(OUTPUT_LIMIT),
                hostError = if (hostErr != 0 || hostMessage.isNotBlank()) {
                    hostMessage.ifBlank { "Ошибка Termux host: $hostErr" }
                } else null
            )
        }
        pending.remove(callbackId)?.complete(result)
    }
}

class TermuxBuildResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TermuxBuildBridge.deliver(intent)
    }
}
}runner"; test -x "${'
        if (command.length > TermuxBuildCommandPolicy.MAX_SHELL_COMMAND_LENGTH) {
            return TermuxBuildResult(-1, "", "", "Скрипт локального сборщика превышает лимит безопасной передачи.")
        }
        return execute(
            context,
            TermuxBuildCommandPolicy.Command.Shell(command),
            timeoutMs = 60_000L
        )
    }

    fun auditLog(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_AUDIT_LOG, "[]") ?: "[]"
        val array = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            runCatching {
                val entry = array.getJSONObject(index)
                val timestamp = java.time.Instant.ofEpochMilli(entry.optLong("time")).toString()
                "$timestamp | exit=${entry.optInt("exit", -1)} | ${entry.optLong("durationMs")}ms | ${entry.optString("cwd")} | ${entry.optString("command")}"
            }.getOrNull()
        }.asReversed()
    }

    private fun recordAudit(context: Context, command: TermuxBuildCommandPolicy.Command, exitCode: Int, durationMs: Long) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = runCatching { org.json.JSONArray(prefs.getString(PREF_AUDIT_LOG, "[]")) }.getOrNull()
            ?: org.json.JSONArray()
        val newArray = org.json.JSONArray()
        val start = (current.length() - MAX_AUDIT_ENTRIES + 1).coerceAtLeast(0)
        for (index in start until current.length()) {
            newArray.put(current.getJSONObject(index))
        }
        val rawCommand = when (command) {
            TermuxBuildCommandPolicy.Command.Doctor -> "doctor"
            TermuxBuildCommandPolicy.Command.Bootstrap -> "bootstrap"
            is TermuxBuildCommandPolicy.Command.Build -> "build ${command.projectId}"
            is TermuxBuildCommandPolicy.Command.Cancel -> "cancel ${command.buildId}"
            is TermuxBuildCommandPolicy.Command.Shell -> command.command
        }
        val safeCommand = rawCommand
            .replace(Regex("(?i)(authorization\\s*:\\s*bearer\\s+)[^\\s]+"), "$1[REDACTED]")
            .replace(Regex("(?i)(token|password|passwd|secret|api[_-]?key)(\\s*[=:]\\s*)[^\\s]+"), "$1$2[REDACTED]")
            .take(180)
        val cwd = if (command is TermuxBuildCommandPolicy.Command.Shell) command.workingDirectory else "~/"
        newArray.put(
            org.json.JSONObject()
                .put("time", System.currentTimeMillis())
                .put("exit", exitCode)
                .put("durationMs", durationMs.coerceAtLeast(0))
                .put("cwd", cwd.take(100))
                .put("command", safeCommand)
        )
        prefs.edit().putString(PREF_AUDIT_LOG, newArray.toString()).apply()
    }

    private val pending = ConcurrentHashMap<String, CompletableDeferred<TermuxBuildResult>>()

    sealed interface Availability {
        data object Ready : Availability
        data object TermuxMissing : Availability
        data object PermissionMissing : Availability
    }

    fun availability(context: Context): Availability {
        val installed = runCatching {
            context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        }.isSuccess
        if (!installed) return Availability.TermuxMissing
        if (ContextCompat.checkSelfPermission(context, RUN_COMMAND_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            return Availability.PermissionMissing
        }
        return Availability.Ready
    }

    suspend fun execute(
        context: Context,
        command: TermuxBuildCommandPolicy.Command,
        timeoutMs: Long = 20 * 60 * 1000L
    ): TermuxBuildResult {
        if (command is TermuxBuildCommandPolicy.Command.Shell && !isFullAccessEnabled(context)) {
            return TermuxBuildResult(-1, "", "", "Полный доступ к Termux отключён в настройках MegaAgent.")
        }
        when (availability(context)) {
            Availability.TermuxMissing -> return TermuxBuildResult(-1, "", "", "Termux не установлен.")
            Availability.PermissionMissing -> return TermuxBuildResult(
                -1, "", "", "Не выдано разрешение Android на запуск команд в Termux."
            )
            Availability.Ready -> Unit
        }
        val arguments = TermuxBuildCommandPolicy.arguments(command)
            ?: return TermuxBuildResult(-1, "", "", "Недопустимый идентификатор проекта или сборки.")
        val startedAt = System.currentTimeMillis()
        var auditExitCode = -1
        val callbackId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<TermuxBuildResult>()
        pending[callbackId] = deferred
        val callbackIntent = Intent(context, TermuxBuildResultReceiver::class.java)
            .putExtra(CALLBACK_ID, callbackId)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestIds.incrementAndGet(),
            callbackIntent,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE
        )
        val intent = Intent(ACTION_RUN_COMMAND).apply {
            setClassName(TERMUX_PACKAGE, RUN_SERVICE)
            putExtra(EXTRA_COMMAND_PATH, TermuxBuildCommandPolicy.executablePath(command))
            putExtra(EXTRA_ARGUMENTS, arguments)
            putExtra(EXTRA_WORKDIR, TermuxBuildCommandPolicy.workingDirectory(command))
            putExtra(EXTRA_BACKGROUND, true)
            putExtra(EXTRA_COMMAND_LABEL, if (command is TermuxBuildCommandPolicy.Command.Shell) "MegaAgent full Termux shell" else "MegaAgent Android build")
            putExtra(EXTRA_COMMAND_DESCRIPTION, if (command is TermuxBuildCommandPolicy.Command.Shell) "Выполняется команда Bash с включённым полным доступом Termux." else "Выполняется фиксированная команда локального сборщика MegaAgent.")
            putExtra(EXTRA_PENDING_INTENT, pendingIntent)
        }
        try {
            context.startService(intent)
            val result = withTimeout(timeoutMs) { deferred.await() }
            auditExitCode = result.exitCode
            return result
        } catch (failure: SecurityException) {
            return TermuxBuildResult(-1, "", "", "Termux отклонил запуск. Проверьте RUN_COMMAND и allow-external-apps.")
        } finally {
            pending.remove(callbackId)
            pendingIntent.cancel()
            runCatching { recordAudit(context, command, auditExitCode, System.currentTimeMillis() - startedAt) }
        }
    }

    internal fun deliver(intent: Intent?) {
        val callbackId = intent?.getStringExtra(CALLBACK_ID) ?: return
        val bundle = intent.getBundleExtra(EXTRA_PLUGIN_RESULT_BUNDLE)
        val result = if (bundle == null) {
            TermuxBuildResult(-1, "", "", "Termux вернул пустой результат выполнения.")
        } else {
            val hostErr = bundle.getInt(RESULT_ERR, 0)
            val hostMessage = bundle.getString(RESULT_ERRMSG).orEmpty().take(OUTPUT_LIMIT)
            TermuxBuildResult(
                exitCode = bundle.getInt(RESULT_EXIT_CODE, -1),
                stdout = bundle.getString(RESULT_STDOUT).orEmpty().take(OUTPUT_LIMIT),
                stderr = bundle.getString(RESULT_STDERR).orEmpty().take(OUTPUT_LIMIT),
                hostError = if (hostErr != 0 || hostMessage.isNotBlank()) {
                    hostMessage.ifBlank { "Ошибка Termux host: $hostErr" }
                } else null
            )
        }
        pending.remove(callbackId)?.complete(result)
    }
}

class TermuxBuildResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TermuxBuildBridge.deliver(intent)
    }
}
}runner"; echo RUNNER_INSTALLED"""
        if (command.length > TermuxBuildCommandPolicy.MAX_SHELL_COMMAND_LENGTH) {
            return TermuxBuildResult(-1, "", "", "Скрипт локального сборщика превышает лимит безопасной передачи.")
        }
        return execute(
            context,
            TermuxBuildCommandPolicy.Command.Shell(command),
            timeoutMs = 60_000L
        )
    }

    fun auditLog(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_AUDIT_LOG, "[]") ?: "[]"
        val array = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            runCatching {
                val entry = array.getJSONObject(index)
                val timestamp = java.time.Instant.ofEpochMilli(entry.optLong("time")).toString()
                "$timestamp | exit=${entry.optInt("exit", -1)} | ${entry.optLong("durationMs")}ms | ${entry.optString("cwd")} | ${entry.optString("command")}"
            }.getOrNull()
        }.asReversed()
    }

    private fun recordAudit(context: Context, command: TermuxBuildCommandPolicy.Command, exitCode: Int, durationMs: Long) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = runCatching { org.json.JSONArray(prefs.getString(PREF_AUDIT_LOG, "[]")) }.getOrNull()
            ?: org.json.JSONArray()
        val newArray = org.json.JSONArray()
        val start = (current.length() - MAX_AUDIT_ENTRIES + 1).coerceAtLeast(0)
        for (index in start until current.length()) {
            newArray.put(current.getJSONObject(index))
        }
        val rawCommand = when (command) {
            TermuxBuildCommandPolicy.Command.Doctor -> "doctor"
            TermuxBuildCommandPolicy.Command.Bootstrap -> "bootstrap"
            is TermuxBuildCommandPolicy.Command.Build -> "build ${command.projectId}"
            is TermuxBuildCommandPolicy.Command.Cancel -> "cancel ${command.buildId}"
            is TermuxBuildCommandPolicy.Command.Shell -> command.command
        }
        val safeCommand = rawCommand
            .replace(Regex("(?i)(authorization\\s*:\\s*bearer\\s+)[^\\s]+"), "$1[REDACTED]")
            .replace(Regex("(?i)(token|password|passwd|secret|api[_-]?key)(\\s*[=:]\\s*)[^\\s]+"), "$1$2[REDACTED]")
            .take(180)
        val cwd = if (command is TermuxBuildCommandPolicy.Command.Shell) command.workingDirectory else "~/"
        newArray.put(
            org.json.JSONObject()
                .put("time", System.currentTimeMillis())
                .put("exit", exitCode)
                .put("durationMs", durationMs.coerceAtLeast(0))
                .put("cwd", cwd.take(100))
                .put("command", safeCommand)
        )
        prefs.edit().putString(PREF_AUDIT_LOG, newArray.toString()).apply()
    }

    private val pending = ConcurrentHashMap<String, CompletableDeferred<TermuxBuildResult>>()

    sealed interface Availability {
        data object Ready : Availability
        data object TermuxMissing : Availability
        data object PermissionMissing : Availability
    }

    fun availability(context: Context): Availability {
        val installed = runCatching {
            context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        }.isSuccess
        if (!installed) return Availability.TermuxMissing
        if (ContextCompat.checkSelfPermission(context, RUN_COMMAND_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            return Availability.PermissionMissing
        }
        return Availability.Ready
    }

    suspend fun execute(
        context: Context,
        command: TermuxBuildCommandPolicy.Command,
        timeoutMs: Long = 20 * 60 * 1000L
    ): TermuxBuildResult {
        if (command is TermuxBuildCommandPolicy.Command.Shell && !isFullAccessEnabled(context)) {
            return TermuxBuildResult(-1, "", "", "Полный доступ к Termux отключён в настройках MegaAgent.")
        }
        when (availability(context)) {
            Availability.TermuxMissing -> return TermuxBuildResult(-1, "", "", "Termux не установлен.")
            Availability.PermissionMissing -> return TermuxBuildResult(
                -1, "", "", "Не выдано разрешение Android на запуск команд в Termux."
            )
            Availability.Ready -> Unit
        }
        val arguments = TermuxBuildCommandPolicy.arguments(command)
            ?: return TermuxBuildResult(-1, "", "", "Недопустимый идентификатор проекта или сборки.")
        val startedAt = System.currentTimeMillis()
        var auditExitCode = -1
        val callbackId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<TermuxBuildResult>()
        pending[callbackId] = deferred
        val callbackIntent = Intent(context, TermuxBuildResultReceiver::class.java)
            .putExtra(CALLBACK_ID, callbackId)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestIds.incrementAndGet(),
            callbackIntent,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE
        )
        val intent = Intent(ACTION_RUN_COMMAND).apply {
            setClassName(TERMUX_PACKAGE, RUN_SERVICE)
            putExtra(EXTRA_COMMAND_PATH, TermuxBuildCommandPolicy.executablePath(command))
            putExtra(EXTRA_ARGUMENTS, arguments)
            putExtra(EXTRA_WORKDIR, TermuxBuildCommandPolicy.workingDirectory(command))
            putExtra(EXTRA_BACKGROUND, true)
            putExtra(EXTRA_COMMAND_LABEL, if (command is TermuxBuildCommandPolicy.Command.Shell) "MegaAgent full Termux shell" else "MegaAgent Android build")
            putExtra(EXTRA_COMMAND_DESCRIPTION, if (command is TermuxBuildCommandPolicy.Command.Shell) "Выполняется команда Bash с включённым полным доступом Termux." else "Выполняется фиксированная команда локального сборщика MegaAgent.")
            putExtra(EXTRA_PENDING_INTENT, pendingIntent)
        }
        try {
            context.startService(intent)
            val result = withTimeout(timeoutMs) { deferred.await() }
            auditExitCode = result.exitCode
            return result
        } catch (failure: SecurityException) {
            return TermuxBuildResult(-1, "", "", "Termux отклонил запуск. Проверьте RUN_COMMAND и allow-external-apps.")
        } finally {
            pending.remove(callbackId)
            pendingIntent.cancel()
            runCatching { recordAudit(context, command, auditExitCode, System.currentTimeMillis() - startedAt) }
        }
    }

    internal fun deliver(intent: Intent?) {
        val callbackId = intent?.getStringExtra(CALLBACK_ID) ?: return
        val bundle = intent.getBundleExtra(EXTRA_PLUGIN_RESULT_BUNDLE)
        val result = if (bundle == null) {
            TermuxBuildResult(-1, "", "", "Termux вернул пустой результат выполнения.")
        } else {
            val hostErr = bundle.getInt(RESULT_ERR, 0)
            val hostMessage = bundle.getString(RESULT_ERRMSG).orEmpty().take(OUTPUT_LIMIT)
            TermuxBuildResult(
                exitCode = bundle.getInt(RESULT_EXIT_CODE, -1),
                stdout = bundle.getString(RESULT_STDOUT).orEmpty().take(OUTPUT_LIMIT),
                stderr = bundle.getString(RESULT_STDERR).orEmpty().take(OUTPUT_LIMIT),
                hostError = if (hostErr != 0 || hostMessage.isNotBlank()) {
                    hostMessage.ifBlank { "Ошибка Termux host: $hostErr" }
                } else null
            )
        }
        pending.remove(callbackId)?.complete(result)
    }
}

class TermuxBuildResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TermuxBuildBridge.deliver(intent)
    }
}
