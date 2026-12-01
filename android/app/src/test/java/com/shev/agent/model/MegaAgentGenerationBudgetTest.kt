package com.shev.agent.model

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlinx.coroutines.runBlocking

class MegaAgentGenerationBudgetTest {
    @Test
    fun ordinaryChatDoesNotUseAnArbitrarySmallGenerationBudget() {
        var requestedTokenBudget = -1
        val model = BonsaiHarnessModel { _, maxTokens ->
            requestedTokenBudget = maxTokens
            "Короткий ответ."
        }

        val report = runBlocking {
            MegaAgentHarness(
                model = model,
                tools = emptyList(),
                executeTool = { error("Обычный чат не должен вызывать инструменты.") }
            ).run("Привет")
        }

        assertEquals(Int.MAX_VALUE, requestedTokenBudget)
        assertEquals("Короткий ответ.", report.answer)
    }
}
