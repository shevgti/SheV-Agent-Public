package com.shev.agent.model

/**
 * Browser operations that can alter remote state or submit user data.
 * Navigation and observation stay read-only; every operation in this set
 * requires a fresh, one-action confirmation from the host UI.
 */
object BrowserActionApprovalPolicy {
    private val confirmationRequired = setOf(
        "browser_click",
        "browser_type_text",
        "browser_select_option",
        "browser_press_keys",
        "browser_long_press"
    )

    fun requiresConfirmation(toolName: String): Boolean =
        toolName in confirmationRequired
}
