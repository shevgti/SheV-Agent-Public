package com.shev.agent.data

import java.util.Locale

/** Search the complete local transcript by meaningful terms; broad recall requests return recent context. */
internal object ConversationMemorySearch {
    data class Entry(
        val role: String,
        val text: String,
        val createdAtEpochMillis: Long
    )

    data class Result(
        val entries: List<Entry>,
        val totalMatches: Int,
        val broadRecall: Boolean
    )

    fun search(entries: List<Entry>, query: String, resultLimit: Int): Result {
        require(resultLimit > 0)
        val terms = tokenize(query).filterNot { it in STOP_WORDS }.toSet()
        if (terms.isEmpty()) {
            return Result(entries.takeLast(resultLimit), entries.size, broadRecall = true)
        }

        val ranked = entries.mapNotNull { entry ->
            val messageTerms = tokenize(entry.text)
            val score = terms.sumOf { term ->
                if (messageTerms.any { word ->
                    word == term || word.startsWith(term) || (term.length >= 5 && term.startsWith(word))
                }) 1 else 0
            }
            if (score == 0) null else entry to score
        }.sortedWith(
            compareByDescending<Pair<Entry, Int>> { it.second }
                .thenByDescending { it.first.createdAtEpochMillis }
        )
        val selected = ranked.take(resultLimit).map { it.first }.sortedBy { it.createdAtEpochMillis }
        return Result(selected, ranked.size, broadRecall = false)
    }

    private fun tokenize(value: String): List<String> =
        Regex("[\\p{L}\\p{N}]{3,}")
            .findAll(value.lowercase(Locale.ROOT).replace('ё', 'е'))
            .map { it.value }
            .toList()

    private val STOP_WORDS = setOf(
        "проверь", "проверьте", "свою", "свой", "моя", "мою", "мое", "мой",
        "память", "вспомни", "найди", "поиск", "поищи", "посмотри", "пожалуйста",
        "что", "как", "где", "когда", "мне", "для", "это", "есть", "или", "and",
        "the", "your", "memory", "recall", "check", "search"
    )
}
