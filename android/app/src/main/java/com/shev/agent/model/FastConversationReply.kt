package com.shev.agent.model

/**
 * Deterministic replies for tiny social turns. These must not invoke the language model:
 * decoding a multi-billion parameter model just to answer "Привет" is unnecessary.
 */
internal object FastConversationReply {
    fun forMessage(message: String): String? {
        val normalized = message.trim()
            .lowercase()
            .replace(Regex("[\\u200B-\\u200D\\uFEFF]"), "")
            .replace(Regex("[!,.?…]+$"), "")
            .trim()
        return when (normalized) {
            "привет", "приветик", "здравствуй", "здравствуйте", "доброе утро",
            "добрый день", "добрый вечер", "хай", "hello", "hi" ->
                "Привет! Рад тебя видеть. Чем займёмся?"
            "спасибо", "спасибо тебе", "благодарю" ->
                "Пожалуйста! Обращайся."
            "пока", "до свидания", "до встречи" ->
                "Пока! До встречи."
            "как дела", "как ты" ->
                "Всё хорошо — я на связи и готов помочь. А у тебя как?"
            else -> null
        }
    }
}
