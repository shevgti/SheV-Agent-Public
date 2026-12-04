package com.shev.agent.model

/**
 * Deterministic, cheap router. It must not call Bonsai or initialize Android tools.
 * Plain conversation stays on the direct path; only action-oriented or complex work
 * enters the tool harness.
 */
internal object MegaAgentTaskRouter {
    fun shouldUseHarness(message: String): Boolean =
        requiresTools(message) || requiresComplexWorkflow(message)

    fun requiresTools(message: String): Boolean {
        val text = message.lowercase()
        return listOf(
            "model_info", "model info", "self_improve", "self_heal", "cli_hub", "cli hub",
            "agent_status", "статус агента", "состояние агента", "memory_search", "память",
            "вспомни", "найди в памяти", "sandbox", "песочница", "shell", "bash", "termux", "термукс", "терминал", "gradle", "apk", "собери apk", "bash", "termux", "термукс", "терминал", "gradle", "apk", "собери apk",
            "самодиагностика", "самовосстановление", "самоулучшение", "информация о модели",
            "параметры модели", "какая модель", "характеристики модели",
            "найди", "поищи", "проверь", "открой", "скачай", "загрузи", "галерея", "фото",
            "браузер", "сайт", "страницу", "страниц", "зайди на", "перейди на",
            "посмотри экран", "посмотри на экране", "что на экране", "скриншот", "сделай скрин",
            "прочитай файл", "прочитай пап", "покажи пап", "список файлов",
            "в интернете", "в сети", "погода", "курс валют", "забронируй",
            "отправь", "создай файл", "измени файл", "установи приложение", "собери apk", "сборка apk", "скомпилируй приложение", "собери apk", "сборка apk", "скомпилируй приложение"
        ).any { it in text }
    }

    fun requiresComplexWorkflow(message: String): Boolean {
        val text = message.lowercase()
        return listOf(
            "разработ", "исслед", "сравн", "проверь", "исправ", "создай", "спроект",
            "архитект", "составь план", "проанализ", "найди и", "сделай приложение",
            "проект", "несколько этап"
        ).any { it in text } || message.length >= 320
    }
}
