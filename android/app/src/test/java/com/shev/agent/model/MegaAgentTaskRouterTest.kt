package com.shev.agent.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MegaAgentTaskRouterTest {
    @Test
    fun keepsOrdinaryConversationOnDirectPath() {
        assertFalse(MegaAgentTaskRouter.shouldUseHarness("Привет"))
        assertFalse(MegaAgentTaskRouter.shouldUseHarness("Объясни, что такое рекурсия"))
    }

    @Test
    fun routesExplicitExternalAndDeviceActionsToHarness() {
        assertTrue(MegaAgentTaskRouter.shouldUseHarness("Найди информацию в интернете"))
        assertTrue(MegaAgentTaskRouter.shouldUseHarness("Открой сайт example.com"))
        assertTrue(MegaAgentTaskRouter.shouldUseHarness("Посмотри экран телефона"))
        assertTrue(MegaAgentTaskRouter.shouldUseHarness("Прочитай файл report.txt"))
    }

    @Test
    fun routesComplexMultiStepWorkToHarness() {
        assertTrue(MegaAgentTaskRouter.shouldUseHarness("Исследуй и сравни несколько архитектур, составь план"))
        assertTrue(MegaAgentTaskRouter.shouldUseHarness("x".repeat(320)))
    }
    @Test fun termuxAndApkBuildRequestsUseToolHarness() {
        assertTrue(MegaAgentTaskRouter.shouldUseHarness("Открой Termux и проверь Java"))
        assertTrue(MegaAgentTaskRouter.shouldUseHarness("Собери APK приложения"))
        assertTrue(MegaAgentTaskRouter.shouldUseHarness("Запусти gradle assembleDebug"))
    }

}
