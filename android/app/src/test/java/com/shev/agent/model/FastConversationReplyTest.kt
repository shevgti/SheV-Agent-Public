package com.shev.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FastConversationReplyTest {
    @Test
    fun greetingReturnsImmediatelyWithoutModelInference() {
        assertEquals("Привет! Рад тебя видеть. Чем займёмся?", FastConversationReply.forMessage("Привет"))
        assertEquals("Привет! Рад тебя видеть. Чем займёмся?", FastConversationReply.forMessage(" ПРИВЕТ! "))
    }

    @Test
    fun commonSocialTurnsHaveShortReplies() {
        assertEquals("Пожалуйста! Обращайся.", FastConversationReply.forMessage("Спасибо"))
        assertEquals("Пока! До встречи.", FastConversationReply.forMessage("Пока"))
        assertEquals("Всё хорошо — я на связи и готов помочь. А у тебя как?", FastConversationReply.forMessage("Как дела?"))
    }

    @Test
    fun substantiveRequestsStillGoToTheModel() {
        assertNull(FastConversationReply.forMessage("Повесели меня"))
        assertNull(FastConversationReply.forMessage("Создай приложение и собери APK"))
        assertNull(FastConversationReply.forMessage("Объясни, как работает Kotlin"))
    }
}
