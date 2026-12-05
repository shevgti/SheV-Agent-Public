package com.shev.agent.model

import org.junit.Assert.assertTrue
import org.junit.Test

class NaturalConversationPromptBuilderTest {

    @Test
    fun promptTeachesIntentAndShortFollowUpUnderstanding() {
        val prompt = NaturalConversationPromptBuilder.build(
            conversationContext = "Пользователь: Повесели меня\\nSheV: Могу рассказать шутку.\\nПользователь: Ага",
            currentMessage = "Давай"
        )

        assertTrue(prompt.contains("короткие ответы"))
        assertTrue(prompt.contains("Если просят повеселить"))
        assertTrue(prompt.contains("Если пользователь отвечает «ага»"))
        assertTrue(prompt.contains("Пользователь: «Повесели меня»"))
        assertTrue(prompt.contains("сразу расскажи шутку"))
        assertTrue(prompt.contains("Давай"))
    }

    @Test
    fun promptExplainsHowToHandleConfusionAndIdentityQuestions() {
        val prompt = NaturalConversationPromptBuilder.build(
            conversationContext = "Пользователь: Что это было?",
            currentMessage = "Ты кто?"
        )

        assertTrue(prompt.contains("Если пользователь пишет «что?»"))
        assertTrue(prompt.contains("Если спрашивают «ты кто?»"))
        assertTrue(prompt.contains("Не выдавай себя за человека"))
        assertTrue(prompt.contains("Я ИИ-собеседник"))
        assertTrue(prompt.contains("Я неудачно пошутил"))
    }

    @Test
    fun currentMessageComesAfterContextAndIsNotTruncated() {
        val context = "Старый контекст".repeat(1_000)
        val current = "ВАЖНОЕ НОВОЕ СООБЩЕНИЕ"

        val prompt = NaturalConversationPromptBuilder.build(context, current)

        assertTrue(prompt.length < 10_000 + current.length)
        assertTrue(prompt.indexOf("</conversation>") < prompt.indexOf("<current_message>"))
        assertTrue(prompt.endsWith("Ответь непосредственно на него."))
        assertTrue(prompt.contains(current))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsBlankCurrentMessage() {
        NaturalConversationPromptBuilder.build("", "   ")
    }
}
