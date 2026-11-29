package com.shev.agent.model

import com.shev.agent.AgentCapability
import com.shev.agent.tools.AgentToolDescriptor
import com.shev.agent.tools.AgentToolExecutionResult
import com.shev.agent.tools.AgentToolExecutionStatus
import com.google.gson.JsonObject
import com.shev.agent.tools.AgentToolRequest

/**
 * Bonsai adapter for MegaAgent's first-party execution harness.
 *
 * One bounded controller is the default. Specialist swarms are intentionally not
 * used as a substitute for reliable tool execution; they can be added later behind
 * measured evaluation gates. Visible UI navigation is available only through the user's
 * enabled Accessibility service; high-impact actions remain outside this conversational loop.
 */
internal class BonsaiAgentTeam(
    private val backend: BonsaiNativeBackend,
    private val toolDescriptors: List<AgentToolDescriptor> = emptyList(),
    private val invokeTool: suspend (AgentToolRequest) -> AgentToolExecutionResult = {
        AgentToolExecutionResult(
            com.shev.agent.tools.AgentToolExecutionStatus.TOOL_NOT_FOUND
        )
    }
) {
    private val conversationalCapabilities = setOf(
        AgentCapability.ANALYZE_DATA,
        AgentCapability.READ_LOCAL_DATA,
        AgentCapability.READ_REMOTE_DATA,
        AgentCapability.CREATE_DRAFT,
        AgentCapability.CONTROL_VISIBLE_UI
    )

    suspend fun answer(
        request: String,
        currentMessage: String = request,
        verifiedSkillContext: String = ""
    ): String {
        require(currentMessage.isNotBlank()) { "Пустой запрос MegaAgent." }

        if (isCapabilityQuestion(currentMessage)) {
            return describeCapabilities()
        }

        // Deterministic host routing for simple foreground-UI commands avoids relying
        // on a small quantized model to emit a perfectly formatted tool-call JSON object.
        val directUiCommand = parseDirectUiCommand(currentMessage)
        if (directUiCommand != null) {
            val descriptor = toolDescriptors.firstOrNull { it.id == "device_ui_action" }
                ?: return "Управление экраном пока недоступно: включи службу специальных возможностей MegaAgent в настройках Android."
            val input = JsonObject().apply {
                addProperty("action", directUiCommand.first)
                directUiCommand.second?.let { addProperty("text", it) }
            }.toString()
            val execution = invokeTool(
                AgentToolRequest(
                    toolId = descriptor.id,
                    capability = AgentCapability.CONTROL_VISIBLE_UI,
                    input = input
                )
            )
            return if (execution.status == AgentToolExecutionStatus.COMPLETED &&
                execution.result?.success == true
            ) {
                execution.result.output
            } else {
                execution.result?.output?.takeIf { it.isNotBlank() }
                    ?: "Не удалось выполнить команду интерфейса: ${execution.status}."
            }
        }

        // Ordinary conversation bypasses the tool protocol, but gets a useful
        // response budget instead of the former 128-token truncation.
        if (!requiresHarness(currentMessage)) {
            val prompt = buildString {
                append("Это обычный диалог, не задача для инструментов. ")
                append("Отвечай естественным русским языком, полно и содержательно. ")
                append("Не сокращай ответ искусственно: раскрывай важные детали, ")
                append("объясняй выводы и давай завершённый ответ по запросу. ")
                append("Не выводи JSON, не перечисляй инструменты и не заявляй о действиях, которых не выполнял.\n")
                if (request.isNotBlank()) append("Контекст беседы:\n").append(request.takeLast(1_100)).append("\n")
                append("Сообщение пользователя:\n").append(currentMessage.take(1_000))
            }
            return backend.generate(prompt.take(3_200), 1_024).trim()
        }

        // Only read operations and local drafts enter this direct conversational harness.
        // File writes, installation, publication, deletion, security and device settings
        // must go through the durable plan + explicit approval + host verification path.
        val safeTools = toolDescriptors.filter { descriptor ->
            descriptor.capabilities.isNotEmpty() &&
                descriptor.capabilities.all { it in conversationalCapabilities }
        }

        val harness = MegaAgentHarness(
            model = BonsaiHarnessModel { prompt, maxTokens ->
                backend.generate(prompt, maxTokens)
            },
            tools = safeTools,
            executeTool = invokeTool,
            limits = MegaAgentHarness.Limits(
                maxModelCalls = 8,
                maxToolSteps = 5,
                maxTokensPerCall = 768,
                maxRequestChars = 1_400,
                maxContextChars = 1_100,
                maxToolOutputChars = 1_000
            )
        )
        return harness.run(
            request = currentMessage,
            conversationContext = request,
            verifiedSkillContext = verifiedSkillContext
        ).answer.trim()
    }

    private fun isCapabilityQuestion(request: String): Boolean {
        val text = request.lowercase()
        return listOf(
            "что умеешь", "что ты умеешь", "какие у тебя возможности",
            "какие инструменты", "ты текстовый агент", "есть ли доступ",
            "можешь управлять телефоном"
        ).any { it in text }
    }

    private fun describeCapabilities(): String {
        val available = toolDescriptors.filter { descriptor ->
            descriptor.capabilities.isNotEmpty() &&
                descriptor.capabilities.all { it in conversationalCapabilities }
        }
        return buildString {
            appendLine("Я не только текстовый чат: MegaAgent может вызывать реальные инструменты приложения.")
            if (available.isEmpty()) {
                appendLine("Сейчас доступных инструментов нет.")
            } else {
                appendLine("Сейчас доступны:")
                available.forEach { appendLine("• ${it.title}: ${it.description}") }
            }
            if (available.none { it.id == "device_ui_action" }) {
                appendLine("Управление экраном телефона появится после включения службы специальных возможностей MegaAgent в Android.")
            }
            append("Платежи, отправка сообщений, публикации, удаление и изменение настроек безопасности не выполняются автоматически.")
        }.trim()
    }

    private fun parseDirectUiCommand(request: String): Pair<String, String?>? {
        val text = request.trim()
        val normalized = text.lowercase()
        if (normalized in setOf("назад", "нажми назад", "вернись назад")) return "back" to null
        if (normalized in setOf("домой", "на главный экран", "нажми домой")) return "home" to null
        if (normalized in setOf("недавние", "последние приложения", "открой недавние")) return "recents" to null
        if (listOf("посмотри на экран", "что сейчас на экране", "прочитай экран").any { it in normalized }) {
            return "inspect" to null
        }
        val tap = Regex("(?i)^(?:нажми|кликни|выбери)\\s+(.+)$").find(text)
        if (tap != null) {
            val target = tap.groupValues[1].trim()
                .removePrefix("на кнопку ").removePrefix("кнопку ")
                .trim().trim('"', '«', '»', ' ', '\u0027')
            if (target.isNotBlank()) return "tap_text" to target
        }
        val type = Regex("(?i)^(?:введи|напечатай|набери)\\s+(.+)$").find(text)
        if (type != null) {
            val value = type.groupValues[1].trim().trim('"', '«', '»', ' ', '\u0027')
            if (value.isNotBlank()) return "type_text" to value
        }
        return null
    }

    private fun requiresHarness(request: String): Boolean {
        val text = request.lowercase()
        val actionIntent = listOf(
            "найди", "поищи", "проверь", "открой", "перейди", "зайди", "скачай", "загрузи",
            "галере", "фото", "браузер", "сайт", "страниц", "прочитай файл", "покажи пап",
            "список файлов", "в интернете", "в сети", "погода", "курс валют", "забронируй",
            "отправь", "создай файл", "измени файл", "исправь", "разработ", "собери",
            "запусти тест", "протестируй", "обнови приложение", "установи приложение",
            "посмотри на экране", "сделай задачу", "выполни задачу",
            "нажми", "кликни", "введи текст", "напечатай", "назад", "домой",
            "что умеешь", "какие у тебя возможности", "какие инструменты", "ты текстовый агент",
            "управляй телефоном", "управлять телефоном", "есть ли доступ"
        ).any { it in text }
        val multiStepIntent = listOf(
            "исслед", "сравн", "спроект", "архитект", "составь план", "проанализ",
            "найди и", "сделай приложение", "несколько этап", "проект"
        ).any { it in text }
        return actionIntent || multiStepIntent || request.length >= 320
    }
}
