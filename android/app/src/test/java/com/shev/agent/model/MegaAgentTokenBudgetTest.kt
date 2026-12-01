package com.shev.agent.model

import org.junit.Assert.assertEquals
import org.junit.Test

class MegaAgentTokenBudgetTest {
    @Test
    fun keepsShortChatAndToolBudgetsExplicitAndBounded() {
        assertEquals(1_024, MegaAgentTokenBudgets.CHAT)
        assertEquals(2_048, MegaAgentTokenBudgets.TOOL_WORKFLOW)
        assertEquals(2_048, MegaAgentHarness.Limits().maxTokensPerCall)
    }
}
