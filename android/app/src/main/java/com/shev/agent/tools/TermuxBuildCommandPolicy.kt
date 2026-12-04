package com.shev.agent.tools

/**
 * Closed command contract for the optional local Termux build host.
 *
 * Model output is never accepted as an executable path, shell fragment, Gradle task,
 * working directory, or environment variable.
 */
object TermuxBuildCommandPolicy {
    const val RUNNER_PATH = "~/ .megaagent/bin/megaagent-build".replace(" ", "")
    const val MAX_PROJECT_ID_LENGTH = 48

    sealed interface Command {
        data object Doctor : Command
        data class Build(val projectId: String) : Command
        data class Cancel(val buildId: String) : Command
    }

    fun arguments(command: Command): Array<String>? = when (command) {
        Command.Doctor -> arrayOf("doctor")
        is Command.Build -> if (isValidProjectId(command.projectId)) {
            arrayOf("build", command.projectId)
        } else null
        is Command.Cancel -> if (isValidBuildId(command.buildId)) {
            arrayOf("cancel", command.buildId)
        } else null
    }

    fun isValidProjectId(value: String): Boolean =
        value.length in 1..MAX_PROJECT_ID_LENGTH &&
            value.matches(Regex("[a-z0-9][a-z0-9-]{0,47}"))

    fun isValidBuildId(value: String): Boolean =
        value.length in 1..64 && value.matches(Regex("[A-Za-z0-9_-]{1,64}"))
}
