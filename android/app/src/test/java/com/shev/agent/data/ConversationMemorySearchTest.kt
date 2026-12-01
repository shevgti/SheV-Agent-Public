package com.shev.agent.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationMemorySearchTest {
    private val entries = listOf(
        ConversationMemorySearch.Entry("user", "Мы обсуждали настройку MegaAgent и локальную модель.", 1L),
        ConversationMemorySearch.Entry("assistant", "Для MegaAgent выбрали Bonsai и автономный цикл действий.", 2L),
        ConversationMemorySearch.Entry("user", "Потом разбирали ошибку памяти на телефоне.", 3L),
        ConversationMemorySearch.Entry("assistant", "Исправление памяти требует поиска по всей истории.", 4L)
    )

    @Test
    fun broadMemoryCheckReturnsRecentStoredContextInsteadOfExactPhraseOnly() {
        val result = ConversationMemorySearch.search(entries, "проверь свою память", resultLimit = 3)
        assertTrue(result.broadRecall)
        assertEquals(4, result.totalMatches)
        assertEquals(listOf(2L, 3L, 4L), result.entries.map { it.createdAtEpochMillis })
    }

    @Test
    fun topicSearchFindsRussianWordFormsAcrossTheArchive() {
        val result = ConversationMemorySearch.search(entries, "вспомни про MegaAgent", resultLimit = 10)
        assertEquals(2, result.totalMatches)
        assertTrue(result.entries.all { "MegaAgent" in it.text })
    }

    @Test
    fun unmatchedSpecificSearchDoesNotPretendToFindResults() {
        val result = ConversationMemorySearch.search(entries, "космический корабль", resultLimit = 10)
        assertEquals(0, result.totalMatches)
        assertTrue(result.entries.isEmpty())
    }
    @Test
    fun russianInflectionsMatchTheSameMemoryTopic() {
        val result = ConversationMemorySearch.search(
            listOf(ConversationMemorySearch.Entry("user", "Мы обсуждали память телефона и свободную память.", 10L)),
            "вспомни о памяти телефоне",
            resultLimit = 5
        )
        assertEquals(1, result.totalMatches)
        assertEquals(10L, result.entries.single().createdAtEpochMillis)
    }

    @Test
    fun searchIncludesMatchesOlderThanTheFormerOneHundredTwentyMessageWindow() {
        val archive = (1L..150L).map { index ->
            ConversationMemorySearch.Entry(
                role = "user",
                text = if (index == 1L) "Мой телефон POCO F8 Ultra имеет 16 ГБ оперативной памяти." else "Обычное сообщение номер $index.",
                createdAtEpochMillis = index
            )
        }
        val result = ConversationMemorySearch.search(archive, "POCO F8 Ultra", resultLimit = 8)
        assertEquals(1, result.totalMatches)
        assertEquals(1L, result.entries.single().createdAtEpochMillis)
    }

}
