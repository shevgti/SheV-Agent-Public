package com.shev.agent.tools

/**
 * Closed command contract for the optional local Termux build host.
 *
 * Build operations use a fixed executable and validated IDs. Full-shell operations
 * intentionally accept model-generated shell text only when the user's Termux access
 * switch is enabled and Android/Termux permissions are granted.
 */
object TermuxBuildCommandPolicy {
    const val RUNNER_PATH = "~/.megaagent/bin/megaagent-build"
    const val MAX_PROJECT_ID_LENGTH = 48

    const val TERMUX_BASH_PATH = "/data/data/com.termux/files/usr/bin/bash"
    const val MAX_SHELL_COMMAND_LENGTH = 16_000
    const val MAX_WORKDIR_LENGTH = 1_024

    sealed interface Command {
        data object Doctor : Command
        data object Bootstrap : Command
        data class Build(val projectId: String) : Command
        data class Cancel(val buildId: String) : Command
        data class Shell(val command: String, val workingDirectory: String = "~/") : Command
    }

    fun arguments(command: Command): Array<String>? = when (command) {
        Command.Doctor -> arrayOf("doctor")
        Command.Bootstrap -> arrayOf("bootstrap")
        is Command.Build -> if (isValidProjectId(command.projectId)) {
            arrayOf("build", command.projectId)
        } else null
        is Command.Cancel -> if (isValidBuildId(command.buildId)) {
            arrayOf("cancel", command.buildId)
        } else null
        is Command.Shell -> if (isValidShellCommand(command.command) && isValidWorkingDirectory(command.workingDirectory)) {
            arrayOf("-lc", command.command)
        } else null
    }

    fun executablePath(command: Command): String =
        if (command is Command.Shell) TERMUX_BASH_PATH else RUNNER_PATH

    fun workingDirectory(command: Command): String =
        if (command is Command.Shell) command.workingDirectory else "~/"

    fun isValidShellCommand(value: String): Boolean =
        value.isNotBlank() && value.length <= MAX_SHELL_COMMAND_LENGTH && !value.contains('\u0000')

    fun isValidWorkingDirectory(value: String): Boolean =
        value.isNotBlank() && value.length <= MAX_WORKDIR_LENGTH && !value.contains('\u0000')

    fun isValidProjectId(value: String): Boolean =
        value.length in 1..MAX_PROJECT_ID_LENGTH &&
            value.matches(Regex("[a-z0-9][a-z0-9-]{0,47}"))

    fun isValidBuildId(value: String): Boolean =
        value.length in 1..64 && value.matches(Regex("[A-Za-z0-9_-]{1,64}"))
}
