package com.shev.agent.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserActionApprovalPolicyTest {
    @Test
    fun observationAndNavigationDoNotRequireMutationApproval() {
        listOf(
            "browser_observe",
            "browser_navigate",
            "browser_scroll",
            "browser_go_back",
            "browser_go_forward",
            "browser_reload",
            "browser_scroll_into_view"
        ).forEach { assertFalse("$it should remain read-only", BrowserActionApprovalPolicy.requiresConfirmation(it)) }
    }

    @Test
    fun remoteStateChangingActionsRequireFreshApproval() {
        listOf(
            "browser_click",
            "browser_type_text",
            "browser_select_option",
            "browser_press_keys",
            "browser_long_press"
        ).forEach { assertTrue("$it must require confirmation", BrowserActionApprovalPolicy.requiresConfirmation(it)) }
    }

    @Test
    fun approvalDetailsMustFitCompletelyOnScreen() {
        assertTrue(BrowserActionApprovalPolicy.canShowCompleteApprovalDetails("x".repeat(2_000)))
        assertFalse(BrowserActionApprovalPolicy.canShowCompleteApprovalDetails("x".repeat(2_001)))
    }

    @Test
    fun unknownAndNewOperationsFailClosed() {
        assertTrue(BrowserActionApprovalPolicy.requiresConfirmation("browser_execute_script"))
        assertTrue(BrowserActionApprovalPolicy.requiresConfirmation("unknown"))
    }
}
