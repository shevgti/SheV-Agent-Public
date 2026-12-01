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
        val terms = tokenize(query).filterNot { it in NORMALIZED_STOP_WORDS }.toSet()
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
            .map { stemRussian(it.value) }
            .toList()

    /**
     * Lightweight Russian inflection normalization for memory lookup.
     * Only common endings are removed, retaining at least three characters.
     */
    private fun stemRussian(word: String): String {
        if (word.length <= 4) return word
        val suffix = RUSSIAN_SUFFIXES.firstOrNull {
            word.endsWith(it) && word.length - it.length >= 3
        }
        val stem = if (suffix == null) word else word.dropLast(suffix.length)
        return stem.removeSuffix("ь").removeSuffix("ъ")
    }

    private val RUSSIAN_SUFFIXES = listOf(
        "иями", "ями", "ами", "его", "ого", "ему", "ому", "ее", "ие",
        "ые", "ое", "ей", "ий", "ый", "ой", "ем", "им", "ым", "ом",
        "ую", "юю", "ая", "яя", "ою", "ею", "ов", "ев", "ам", "ям",
        "ах", "ях", "ы", "и", "а", "я", "у", "ю", "е", "о"
    )

    private val STOP_WORDS = setOf(
        "проверь", "проверьте", "свою", "свой", "моя", "мою", "мое", "мой",
        "память", "вспомни", "найди", "поиск", "поищи", "посмотри", "пожалуйста",
        "что", "как", "где", "когда", "мне", "для", "это", "есть", "или", "and",
        "the", "your", "memory", "recall", "check", "search"
    )
    private val NORMALIZED_STOP_WORDS = STOP_WORDS.map(::stemRussian).toSet()
}
