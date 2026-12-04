package com.shev.agent.model

/**
 * Only observation/navigation operations are safe without a host confirmation.
 * Unknown or newly-added browser operations fail closed until explicitly classified.
 */
object BrowserActionApprovalPolicy {
    const val MAX_APPROVAL_ARGUMENTS_CHARS = 2_000

    fun canShowCompleteApprovalDetails(argumentsJson: String): Boolean =
        argumentsJson.length <= MAX_APPROVAL_ARGUMENTS_CHARS

    private val readOnlyOperations = setOf(
        "browser_observe",
        "browser_navigate",
        "browser_scroll",
        "browser_go_back",
        "browser_go_forward",
        "browser_reload",
        "browser_scroll_into_view"
    )

    fun requiresConfirmation(toolName: String): Boolean =
        toolName !in readOnlyOperations
}
