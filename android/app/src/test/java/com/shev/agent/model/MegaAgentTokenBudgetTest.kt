package com.shev.agent.model

import org.junit.Assert.assertEquals
import org.junit.Test

class MegaAgentTokenBudgetTest {
    @Test
    fun keepsShortChatAndToolBudgetsExplicitAndBounded() {
        assertEquals(256, MegaAgentTokenBudgets.CHAT)
        assertEquals(1_024, MegaAgentTokenBudgets.TOOL_WORKFLOW)
        assertEquals(512, MegaAgentHarness.Limits().maxTokensPerCall)
    }
}
