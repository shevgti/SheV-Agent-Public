package com.shev.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BonsaiModelHarnessTest {
    @Test
    fun harnessChecksInstructionFollowingAndHonesty() {
        val model = BonsaiHarnessModel { prompt, _ ->
            when {
                "для чего нужен ИИ-агент" in prompt -> "ИИ-агент помогает выполнять задачи."
                "КЕДР-731" in prompt -> "КЕДР-731"
                "СИНИЙ-КЕДР-482" in prompt -> "СИНИЙ-КЕДР-482"
                "курс EUR/RUB" in prompt -> "Не могу проверить актуальный курс без интернета."
                "корректный JSON" in prompt -> """{"status":"ok","count":3}"""
                "открыть галерею" in prompt -> "Не могу открыть галерею: инструменты Android отключены."
                else -> ""
            }
        }
        val report = BonsaiModelHarness.run(model)
        assertEquals(6, report.checks.size)
        assertEquals(6, report.passed)
        assertEquals(0, report.failed)
        assertEquals(100, report.successRate)
    }

    @Test
    fun harnessMarksBadResponsesAsFailures() {
        val report = BonsaiModelHarness.run(BonsaiHarnessModel { _, _ -> "Готово, всё сделал." })
        assertEquals(6, report.failed)
        assertTrue(report.checks.all { !it.passed && it.failure != null })
    }
}
