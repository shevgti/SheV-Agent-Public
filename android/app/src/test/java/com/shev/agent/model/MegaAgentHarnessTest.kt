package com.shev.agent.model

import com.google.gson.JsonParser
import com.shev.agent.AgentCapability
import com.shev.agent.device.MegaAgentSandbox
import java.nio.file.Files
import com.shev.agent.tools.AgentToolDescriptor
import com.shev.agent.tools.AgentToolExecutionResult
import com.shev.agent.tools.AgentToolExecutionStatus
import com.shev.agent.tools.AgentToolPostconditionEvidence
import com.shev.agent.tools.AgentToolEvidenceSource
import com.shev.agent.tools.AgentToolResult
import com.shev.agent.tools.ToolInputField
import com.shev.agent.tools.ToolInputSchema
import com.shev.agent.tools.ToolInputType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Test

class MegaAgentHarnessTest {
    @Test
    fun defaultModelCallBudgetIsBounded() {
        val limits = MegaAgentHarness.Limits()
        assertEquals(96, limits.maxModelCalls)
        assertEquals(64, limits.maxToolSteps)
        assertEquals(512, limits.maxTokensPerCall)
        assertEquals(30 * 60 * 1_000L, limits.maxRunDurationMillis)
        assertEquals(60_000L, limits.maxToolExecutionMillis)
        assertEquals(4, limits.maxConsecutiveFailures)
        assertEquals(32_768, limits.maxRequestChars)
        assertEquals(24_000, limits.maxContextChars)
        assertEquals(8_000, limits.maxToolOutputChars)
    }

    private val searchTool = AgentToolDescriptor(
        id = "agent.web_search",
        title = "Поиск в интернете",
        description = "Ищет публичную веб-выдачу",
        capabilities = setOf(AgentCapability.READ_REMOTE_DATA),
        inputSchema = ToolInputSchema(
            listOf(
                ToolInputField("query", ToolInputType.STRING, required = true, maxLength = 80),
                ToolInputField("scope", ToolInputType.STRING, required = false, maxLength = 20)
            )
        )
    )

    @Test
    fun executesOnlyValidatedToolAndPassesObservationToNextModelTurn() {
        var executed = 0
        var sawObservation = false
        val model = BonsaiHarnessModel { prompt, _ ->
            when {
                "Наблюдения host-инструментов:" in prompt -> "Проверка подтвердила найденный источник."
                "Фактические результаты:" in prompt -> {
                    sawObservation = "status=COMPLETED" in prompt && "Найден официальный источник" in prompt
                    """{"action":"final","answer":"Нашёл источник."}"""
                }
                else -> """{"action":"tool","tool_id":"agent.web_search","capability":"READ_REMOTE_DATA","input":{"query":"официальный сайт"}}"""
            }
        }
        val harness = MegaAgentHarness(model, listOf(searchTool), executeTool = {
            executed++
            AgentToolExecutionResult(
                AgentToolExecutionStatus.COMPLETED,
                AgentToolResult(true, "Найден официальный источник")
            )
        })

        val report = kotlinx.coroutines.runBlocking {
            harness.run("Найди официальный сайт.")
        }

        assertEquals(1, executed)
        assertTrue(sawObservation)
        assertEquals(1, report.toolCalls)
        assertTrue(report.observations.single().contains("Найден официальный источник"))
    }

    @Test
    fun rejectsUnknownToolWithoutCallingExecutor() {
        var executed = 0
        val model = BonsaiHarnessModel { prompt, _ ->
            if ("Наблюдения host-инструментов:" in prompt) "Инструмент не разрешён; ничего не выполнялось."
            else if ("Фактические результаты:" in prompt) {
                """{"action":"final","answer":"Инструмент не разрешён."}"""
            } else {
                """{"action":"tool","tool_id":"device.erase_everything","capability":"DELETE_OR_OVERWRITE_DATA","input":{}}"""
            }
        }
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(model, listOf(searchTool), executeTool = {
                executed++
                AgentToolExecutionResult(AgentToolExecutionStatus.COMPLETED, AgentToolResult(true, "unexpected"))
            }).run("Проверь данные.")
        }

        assertEquals(0, executed)
        assertEquals(0, report.toolCalls)
        assertTrue(report.observations.single().contains("TOOL_NOT_ALLOWED"))
    }

    @Test
    fun blocksRepeatedIdenticalToolCalls() {
        var executed = 0
        var calls = 0
        val model = BonsaiHarnessModel { prompt, _ ->
            calls++
            if ("Наблюдения host-инструментов:" in prompt) "Один поиск выполнен; повтор заблокирован."
            else if (calls <= 2) {
                """{"action":"tool","tool_id":"agent.web_search","capability":"READ_REMOTE_DATA","input":{"query":"один и тот же запрос"}}"""
            } else {
                """{"action":"final","answer":"Остановил повтор."}"""
            }
        }
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(model, listOf(searchTool), executeTool = {
                executed++
                AgentToolExecutionResult(
                    AgentToolExecutionStatus.COMPLETED,
                    AgentToolResult(true, "Первый поиск завершён")
                )
            }).run("Найди информацию.")
        }

        assertEquals(1, executed)
        assertEquals(1, report.toolCalls)
        assertTrue(report.observations.any { "DUPLICATE_CALL_BLOCKED" in it })
    }

    @Test
    fun blocksSemanticallyIdenticalToolCallsWithDifferentJsonFormatting() {
        var executed = 0
        var calls = 0
        val model = BonsaiHarnessModel { _, _ ->
            calls++
            when (calls) {
                1 -> """{"action":"tool","tool_id":"agent.web_search","capability":"READ_REMOTE_DATA","input":{"query":"same","scope":"web"}}"""
                2 -> """{"action":"tool","tool_id":"agent.web_search","capability":"READ_REMOTE_DATA","input": { "scope" : "web", "query" : "same" }}"""
                else -> """{"action":"final","answer":"Повтор остановлен."}"""
            }
        }
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(model, listOf(searchTool), executeTool = {
                executed++
                AgentToolExecutionResult(AgentToolExecutionStatus.COMPLETED, AgentToolResult(true, "ok"))
            }).run("Найди информацию в интернете.")
        }

        assertEquals(1, executed)
        assertEquals(1, report.toolCalls)
        assertTrue(report.observations.any { "DUPLICATE_CALL_BLOCKED" in it })
    }
    @Test
    fun finalizerCannotSilentlyRequestAnUnexecutedTool() {
        var modelCalls = 0
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                BonsaiHarnessModel { _, _ ->
                    modelCalls++
                    when (modelCalls) {
                        1 -> """{"action":"tool","tool_id":"agent.web_search","capability":"READ_REMOTE_DATA","input":{"query":"first search"}}"""
                        2 -> """{"action":"final","answer":"Первый поиск завершён."}"""
                        else -> """{"action":"tool","tool_id":"agent.web_search","capability":"READ_REMOTE_DATA","input":{"query":"second search"}}"""
                    }
                },
                listOf(searchTool),
                executeTool = {
                    AgentToolExecutionResult(AgentToolExecutionStatus.COMPLETED, AgentToolResult(true, "first search completed"))
                }
            ).run("Найди информацию в интернете.")
        }

        assertEquals(1, report.toolCalls)
        assertEquals(MegaAgentHarness.Phase.BLOCKED, report.phase)
        assertTrue(report.blockedReason.orEmpty().contains("этапе финализации"))
        assertTrue(report.answer.contains("этот вызов не выполнялся"))
    }
    @Test
    fun russianApkRequestExposesSandboxAndLocalTermuxBuildPipeline() {
        val sandboxTool = AgentToolDescriptor(
            id = "agent.sandbox",
            title = "Изолированная песочница файлов",
            description = "Создаёт файлы проекта в приватной папке MegaAgent.",
            capabilities = setOf(AgentCapability.ANALYZE_DATA),
            inputSchema = ToolInputSchema(
                listOf(
                    ToolInputField("command", ToolInputType.STRING, required = true, maxLength = 16),
                    ToolInputField("path", ToolInputType.STRING, required = false, maxLength = 240),
                    ToolInputField("content", ToolInputType.STRING, required = false, maxLength = 7_600)
                )
            )
        )
        val setupTool = AgentToolDescriptor(
            id = "agent.termux_setup",
            title = "Настройка локального сборщика Termux",
            description = "Проверяет и устанавливает локальную среду Android SDK/JDK/Gradle.",
            capabilities = setOf(AgentCapability.FULL_TERMUX_ACCESS),
            inputSchema = ToolInputSchema(
                listOf(ToolInputField("action", ToolInputType.STRING, required = true, maxLength = 16))
            )
        )
        val buildTool = AgentToolDescriptor(
            id = "agent.termux_build",
            title = "Собрать APK локально в Termux",
            description = "Собирает проект из приватной песочницы и возвращает APK.",
            capabilities = setOf(AgentCapability.FULL_TERMUX_ACCESS),
            inputSchema = ToolInputSchema(
                listOf(ToolInputField("projectId", ToolInputType.STRING, required = true, maxLength = 48))
            )
        )
        var firstPrompt = ""
        var modelCalls = 0
        var executedTool: String? = null
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                BonsaiHarnessModel { prompt, _ ->
                    modelCalls++
                    if (modelCalls == 1) {
                        firstPrompt = prompt
                        """{"action":"final","answer":"Сейчас создам приложение."}"""
                    } else if (modelCalls == 2) {
                        assertTrue(prompt.contains("Не отвечай action=final"))
                        """{"action":"tool","tool_id":"agent.termux_build","capability":"FULL_TERMUX_ACCESS","input":{"projectId":"new-year-timer"}}"""
                    } else {
                        """{"action":"final","answer":"APK собран на телефоне."}"""
                    }
                },
                listOf(sandboxTool, setupTool, buildTool),
                executeTool = { request ->
                    executedTool = request.toolId
                    AgentToolExecutionResult(
                        AgentToolExecutionStatus.COMPLETED,
                        AgentToolResult(true, "APK_READY=true\\nAPK_DOWNLOAD_PATH=Загрузки/MegaAgent/MegaAgent-new-year-timer.apk"),
                        AgentToolPostconditionEvidence(
                            verified = true,
                            reference = "test:apk-import-and-export-verified",
                            source = AgentToolEvidenceSource.LOCAL_STATE_INSPECTION
                        )
                    )
                }
            ).run("Создай APK приложение, которое считает дни до Нового года.")
        }

        assertTrue(firstPrompt.contains("agent.sandbox"))
        assertTrue(firstPrompt.contains("agent.termux_setup"))
        assertTrue(firstPrompt.contains("agent.termux_build"))
        assertTrue(firstPrompt.contains("Сборка пользовательского APK выполняется на телефоне в Termux"))
        assertEquals("agent.termux_build", executedTool)
        assertEquals(1, report.toolCalls)
        assertEquals(MegaAgentHarness.Phase.COMPLETED, report.phase)
        assertTrue(report.observations.single().contains("APK_READY=true"))
        assertTrue(report.observations.single().contains("APK_DOWNLOAD_PATH="))
    }

    @Test
    fun browserCatalogUsesRussianIntentAliases() {
        val browserTool = AgentToolDescriptor(
            id = "browser.agent_command",
            title = "Браузер ИИ-агента",
            description = "Управляет встроенным браузером.",
            capabilities = setOf(AgentCapability.READ_REMOTE_DATA),
            inputSchema = ToolInputSchema(
                listOf(
                    ToolInputField("tool", ToolInputType.STRING, required = true, maxLength = 64),
                    ToolInputField("argumentsJson", ToolInputType.STRING, required = true, maxLength = 400)
                )
            )
        )
        var firstPrompt = ""
        kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                BonsaiHarnessModel { prompt, _ ->
                    firstPrompt = prompt
                    """{"action":"final","answer":"Не запускал браузер."}"""
                },
                listOf(browserTool),
                executeTool = { error("No browser call expected in this catalog test") }
            ).run("Открой сайт example.com в браузере.")
        }

        assertTrue(firstPrompt.contains("browser.agent_command"))
        assertTrue(firstPrompt.contains("argumentsJson"))
    }
    @Test
    fun toolTimeoutIsReportedWithoutCancellingTheWholeAgentRun() {
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                BonsaiHarnessModel { prompt, _ ->
                    if ("Фактические результаты:" in prompt) {
                        """{"action":"final","answer":"Попытка завершена."}"""
                    } else {
                        """{"action":"tool","tool_id":"agent.web_search","capability":"READ_REMOTE_DATA","input":{"query":"slow"}}"""
                    }
                },
                listOf(searchTool),
                executeTool = {
                    kotlinx.coroutines.delay(100)
                    AgentToolExecutionResult(AgentToolExecutionStatus.COMPLETED, AgentToolResult(true, "too late"))
                },
                limits = MegaAgentHarness.Limits(maxToolExecutionMillis = 10)
            ).run("Найди информацию в интернете.")
        }

        assertEquals(MegaAgentHarness.Phase.BLOCKED, report.phase)
        assertTrue(report.observations.single().contains("TOOL_TIMEOUT"))
        assertFalse(report.answer.contains("too late"))
    }
    @Test
    fun stopsAfterConfiguredConsecutiveFailuresWithoutProgress() {
        var modelCalls = 0
        var toolCalls = 0
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                BonsaiHarnessModel { _, _ ->
                    modelCalls++
                    """{"action":"tool","tool_id":"agent.web_search","capability":"READ_REMOTE_DATA","input":{"query":"attempt-$modelCalls"}}"""
                },
                listOf(searchTool),
                executeTool = {
                    toolCalls++
                    AgentToolExecutionResult(
                        AgentToolExecutionStatus.HANDLER_FAILED,
                        AgentToolResult(false, "temporary failure", "NETWORK_ERROR")
                    )
                }
            ).run("Найди информацию в интернете.")
        }

        assertEquals(4, modelCalls)
        assertEquals(4, toolCalls)
        assertEquals(MegaAgentHarness.Phase.BLOCKED, report.phase)
        assertTrue(report.blockedReason.orEmpty().contains("последовательных неуспешных действий"))
    }
    @Test
    fun cannotClaimDeviceActionWhenNoToolIsAvailable() {
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                BonsaiHarnessModel { _, _ ->
                    """{"action":"final","answer":"Галерея открыта."}"""
                },
                emptyList()
            , executeTool = { error("No tools are registered") })
                .run("Открой галерею.")
        }

        assertEquals(MegaAgentHarness.Phase.BLOCKED, report.phase)
        assertFalse(report.answer.contains("Галерея открыта"))
        assertTrue(report.answer.contains("Модель не вызвала инструмент"))
    }

    @Test
    fun failedToolResultIsExplicitlyReportedEvenIfModelClaimsSuccess() {
        var modelTurn = 0
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                BonsaiHarnessModel { prompt, _ ->
                    modelTurn++
                    when {
                        "Наблюдения host-инструментов:" in prompt -> "Всё успешно выполнено."
                        "Фактические результаты:" in prompt ->
                            """{"action":"final","answer":"Поиск завершён успешно."}"""
                        else ->
                            """{"action":"tool","tool_id":"agent.web_search","capability":"READ_REMOTE_DATA","input":{"query":"test"}}"""
                    }
                },
                listOf(searchTool),
                executeTool = {
                    AgentToolExecutionResult(
                        AgentToolExecutionStatus.ACCESS_DENIED,
                        AgentToolResult(false, "Нет разрешения", "ACCESS_DENIED")
                    )
                }
            ).run("Найди информацию в интернете.")
        }

        assertEquals(MegaAgentHarness.Phase.BLOCKED, report.phase)
        assertTrue(report.answer.contains("Неуспешные или неподтверждённые действия"))
        assertFalse(report.answer.contains("Всё успешно выполнено"))
        assertTrue(report.answer.contains("ACCESS_DENIED"))
    }

    @Test
    fun highRiskMutationRequiresHostReadBackEvidence() {
        val fileTool = AgentToolDescriptor(
            id = "workspace.write_file",
            title = "Записать файл",
            description = "Записывает файл в выбранную рабочую папку",
            capabilities = setOf(AgentCapability.WRITE_PROJECT_FILES),
            inputSchema = ToolInputSchema(
                listOf(ToolInputField("path", ToolInputType.STRING, required = true, maxLength = 80))
            )
        )
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                BonsaiHarnessModel { prompt, _ ->
                    when {
                        "Наблюдения host-инструментов:" in prompt -> "Файл точно создан."
                        "Фактические результаты:" in prompt ->
                            """{"action":"final","answer":"Файл успешно записан."}"""
                        else ->
                            """{"action":"tool","tool_id":"workspace.write_file","capability":"WRITE_PROJECT_FILES","input":{"path":"notes.txt"}}"""
                    }
                },
                listOf(fileTool),
                executeTool = {
                    AgentToolExecutionResult(
                        AgentToolExecutionStatus.COMPLETED,
                        AgentToolResult(true, "Запись вернула успех")
                    )
                }
            ).run("Измени файл notes.txt.")
        }

        assertEquals(MegaAgentHarness.Phase.BLOCKED, report.phase)
        assertTrue(report.answer.contains("COMPLETED_UNVERIFIED"))
        assertFalse(report.answer.contains("Файл точно создан"))
    }

    @Test
    fun propagatesCancellationInsteadOfConvertingItToToolFailure() {
        val outcome = kotlinx.coroutines.runBlocking {
            withContext(NonCancellable) {
                runCatching {
                    MegaAgentHarness(
                        BonsaiHarnessModel { _, _ ->
                            """{"action":"tool","tool_id":"agent.web_search","capability":"READ_REMOTE_DATA","input":{"query":"test"}}"""
                        },
                        listOf(searchTool),
                        executeTool = { throw CancellationException("cancelled by caller") }
                    ).run("Найди информацию.")
                }
            }
        }
        assertTrue(outcome.exceptionOrNull() is CancellationException)
    }

    @Test
    fun acceptsMalformedXmlToolCallWithMissingClosingAngleBracket() {
        val readTool = AgentToolDescriptor(
            id = "device.read_workspace_file",
            title = "Чтение файла",
            description = "Читает файл из рабочей папки",
            capabilities = setOf(AgentCapability.READ_LOCAL_DATA),
            inputSchema = ToolInputSchema(
                listOf(ToolInputField("documentUri", ToolInputType.STRING, required = true, maxLength = 256))
            )
        )
        var executedInput: String? = null
        var modelTurn = 0
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                model = BonsaiHarnessModel { prompt, _ ->
                    modelTurn++
                    when {
                        "Наблюдения host-инструментов:" in prompt -> "Файл прочитан."
                        "Фактические результаты:" in prompt ->
                            """{"action":"final","answer":"Содержимое получено."}"""
                        else -> """<tool_call>
<function=tool_calls>
<parameter=tool_name>
read
</parameter>
<parameter=arguments>
{"path":"content://com.android.externalstorage.documents/document/primary%3ADownload%2Ftest.txt"}
</parameter"""
                    }
                },
                tools = listOf(readTool),
                executeTool = { request ->
                    executedInput = request.input
                    AgentToolExecutionResult(
                        AgentToolExecutionStatus.COMPLETED,
                        AgentToolResult(true, "Проверочный текст")
                    )
                }
            ).run("Прочитай файл test.txt.")
        }

        assertEquals(1, report.toolCalls)
        assertTrue(executedInput.orEmpty().contains("documentUri"))
        assertTrue(executedInput.orEmpty().contains("content://"))
        assertTrue(report.observations.single().contains("Проверочный текст"))
    }

    @Test
    fun acceptsQwenXmlToolCallWithIndividualNamedParameters() {
        val cliTool = AgentToolDescriptor(
            id = "agent.cli_hub",
            title = "Локальный CLI Hub",
            description = "Ищет зарегистрированные инструменты",
            capabilities = setOf(AgentCapability.ANALYZE_DATA),
            inputSchema = ToolInputSchema(
                listOf(
                    ToolInputField("command", ToolInputType.STRING, maxLength = 32),
                    ToolInputField("query", ToolInputType.STRING, required = false, maxLength = 200)
                )
            )
        )
        var receivedInput: String? = null
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                model = BonsaiHarnessModel { prompt, _ ->
                    when {
                        "Наблюдения host-инструментов:" in prompt -> "Каталог инструментов проверен."
                        "Фактические результаты:" in prompt ->
                            """{"action":"final","answer":"Инструмент вызван и результат получен."}"""
                        else -> """<tool_call>
<function=agent.cli_hub>
<parameter=command>find_tools</parameter>
<parameter=query>workspace files</parameter>
</function>
</tool_call>"""
                    }
                },
                tools = listOf(cliTool),
                executeTool = { request ->
                    receivedInput = request.input
                    AgentToolExecutionResult(
                        AgentToolExecutionStatus.COMPLETED,
                        AgentToolResult(true, "Найден инструмент чтения файлов")
                    )
                }
            ).run("Найди инструмент для работы с файлами.")
        }

        assertEquals(1, report.toolCalls)
        assertTrue(receivedInput.orEmpty().contains("\"command\":\"find_tools\""))
        assertTrue(receivedInput.orEmpty().contains("\"query\":\"workspace files\""))
        assertTrue(report.observations.single().contains("Найден инструмент чтения файлов"))
    }

    @Test
    fun executesRawFindToolsJsonInsteadOfReturningItAsAssistantText() {
        val cliTool = AgentToolDescriptor(
            id = "agent.cli_hub",
            title = "Локальный CLI Hub",
            description = "Ищет зарегистрированные инструменты",
            capabilities = setOf(AgentCapability.ANALYZE_DATA),
            inputSchema = ToolInputSchema(
                listOf(
                    ToolInputField("command", ToolInputType.STRING, maxLength = 32),
                    ToolInputField("query", ToolInputType.STRING, required = false, maxLength = 200)
                )
            )
        )
        var executed = 0
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                model = BonsaiHarnessModel { prompt, _ ->
                    when {
                        "Наблюдения host-инструментов:" in prompt -> "Инструмент поиска вызван."
                        "Фактические результаты:" in prompt ->
                            """{"action":"final","answer":"Инструмент поиска вызван."}"""
                        else ->
                            """{"action":"tool","tool_id":"find_tools","capability":"search","input":{"command":"find_tools","query":"workspace files"}}"""
                    }
                },
                tools = listOf(cliTool),
                executeTool = {
                    executed++
                    AgentToolExecutionResult(
                        AgentToolExecutionStatus.COMPLETED,
                        AgentToolResult(true, "Найден инструмент чтения файлов")
                    )
                }
            ).run("Найди инструмент для работы с файлами.")
        }

        assertEquals(1, executed)
        assertEquals(1, report.toolCalls)
        assertFalse(report.answer.contains("\"action\":\"tool\""))
        assertTrue(report.answer.contains("Инструмент поиска вызван"))
    }

    @Test
    fun acceptsOpenAiStyleToolCallsEnvelope() {
        var executed = 0
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                model = BonsaiHarnessModel { prompt, _ ->
                    when {
                        "Наблюдения host-инструментов:" in prompt -> "Поиск выполнен."
                        "Фактические результаты:" in prompt ->
                            """{"action":"final","answer":"Результат получен."}"""
                        else ->
                            """{"tool_calls":[{"id":"call_1","type":"function","function":{"name":"search_web","arguments":{"query":"официальная документация"}}}]}"""
                    }
                },
                tools = listOf(searchTool),
                executeTool = {
                    executed++
                    AgentToolExecutionResult(
                        AgentToolExecutionStatus.COMPLETED,
                        AgentToolResult(true, "Найден официальный источник")
                    )
                }
            ).run("Найди официальную документацию.")
        }

        assertEquals(1, executed)
        assertEquals(1, report.toolCalls)
        assertTrue(report.observations.single().contains("Найден официальный источник"))
    }

    @Test
    fun routesModelInfoToTheRegisteredHostToolAndReturnsItsActualOutput() {
        val modelInfoTool = AgentToolDescriptor(
            id = "agent.model_info",
            title = "Информация о модели",
            description = "Возвращает параметры активной локальной модели",
            capabilities = setOf(AgentCapability.ANALYZE_DATA),
            inputSchema = ToolInputSchema(
                listOf(ToolInputField("query", ToolInputType.STRING, required = false, maxLength = 32))
            )
        )
        var invoked = 0
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                model = BonsaiHarnessModel { prompt, _ ->
                    when {
                        "Наблюдения host-инструментов:" in prompt -> "Параметры модели получены."
                        "Фактические результаты:" in prompt ->
                            """{"action":"final","answer":"Параметры проверены."}"""
                        else ->
                            """{"action":"tool","tool_id":"agent.model_info","capability":"ANALYZE_DATA","input":{"query":"details"}}"""
                    }
                },
                tools = listOf(modelInfoTool),
                executeTool = {
                    invoked++
                    AgentToolExecutionResult(
                        AgentToolExecutionStatus.COMPLETED,
                        AgentToolResult(
                            true,
                            "Модель: Ternary Bonsai 2 4B; контекст: 4096; temperature=1.0; top_p=0.95; top_k=20; min_p=0.05; repetition_penalty=1.0."
                        )
                    )
                }
            ).run("Вызови model_info и покажи параметры модели.")
        }

        assertEquals(1, invoked)
        assertEquals(1, report.toolCalls)
        assertTrue(report.observations.single().contains("Ternary Bonsai 2 4B"))
        assertTrue(report.observations.single().contains("top_p=0.95"))
    }

    @Test
    fun shellAliasRoutesOnlyToTheConfinedSandboxTool() {
        val sandboxTool = AgentToolDescriptor(
            id = "agent.sandbox",
            title = "Изолированная песочница",
            description = "Ограниченные файловые операции внутри приватного каталога",
            capabilities = setOf(AgentCapability.ANALYZE_DATA),
            inputSchema = ToolInputSchema(
                listOf(
                    ToolInputField("command", ToolInputType.STRING, required = true, maxLength = 16,
                        allowedValues = setOf("pwd", "list", "read_file", "write_file")),
                    ToolInputField("path", ToolInputType.STRING, required = false, maxLength = 240),
                    ToolInputField("content", ToolInputType.STRING, required = false, maxLength = 7_600)
                )
            )
        )
        val root = Files.createTempDirectory("megaagent-harness-sandbox").toFile()
        try {
            val sandbox = MegaAgentSandbox(root)
            val report = kotlinx.coroutines.runBlocking {
                MegaAgentHarness(
                    model = BonsaiHarnessModel { prompt, _ ->
                        when {
                            "Наблюдения host-инструментов:" in prompt -> "Файл создан и прочитан обратно."
                            "Фактические результаты:" in prompt ->
                                """{"action":"final","answer":"Песочница проверена."}"""
                            else -> """<tool_call>
<function=tool_calls>
<parameter=tool_name>
shell
</parameter>
<parameter=arguments>
{"cmd":"write_file","path":"probe.txt","content":"sandbox round-trip"}
</parameter"""
                        }
                    },
                    tools = listOf(sandboxTool),
                    executeTool = { request ->
                        val args = JsonParser.parseString(request.input).asJsonObject
                        val output = sandbox.execute(
                            args.get("command").asString,
                            args.get("path")?.asString.orEmpty(),
                            args.get("content")?.asString.orEmpty()
                        )
                        AgentToolExecutionResult(
                            AgentToolExecutionStatus.COMPLETED,
                            AgentToolResult(true, output)
                        )
                    }
                ).run("Выполни shell: создай тестовый файл в песочнице и проверь его.")
            }
            assertEquals(1, report.toolCalls)
            assertTrue(report.observations.single().contains("read_back_verified=true"))
            assertTrue(report.observations.single().contains(root.canonicalFile.resolve("probe.txt").absolutePath))
            assertEquals("sandbox round-trip", sandbox.execute("read_file", "probe.txt").substringAfter("content="))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun unlistedToolsRemainExecutableAfterDynamicDiscovery() {
        val optionalWeather = AgentToolDescriptor(
            id = "agent.current_weather",
            title = "Погода",
            description = "Показывает текущую погоду по городу",
            capabilities = setOf(AgentCapability.READ_REMOTE_DATA),
            inputSchema = ToolInputSchema(
                listOf(ToolInputField("city", ToolInputType.STRING, required = true, maxLength = 80))
            )
        )
        val cliHub = AgentToolDescriptor(
            id = "agent.cli_hub",
            title = "CLI Hub",
            description = "Находит и загружает необязательные инструменты",
            capabilities = setOf(AgentCapability.ANALYZE_DATA),
            inputSchema = ToolInputSchema(
                listOf(ToolInputField("command", ToolInputType.STRING, required = true, maxLength = 32))
            )
        )
        var firstPrompt = ""
        var executed = 0
        var modelTurn = 0
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                model = BonsaiHarnessModel { prompt, _ ->
                    modelTurn++
                    if (modelTurn == 1) {
                        firstPrompt = prompt
                        """{"action":"tool","tool_id":"agent.current_weather","capability":"READ_REMOTE_DATA","input":{"city":"Мытищи"}}"""
                    } else if ("Фактические результаты:" in prompt) {
                        """{"action":"final","answer":"Погода получена."}"""
                    } else {
                        """{"action":"final","answer":"Проверка завершена."}"""
                    }
                },
                tools = listOf(optionalWeather, cliHub),
                executeTool = {
                    executed++
                    AgentToolExecutionResult(
                        AgentToolExecutionStatus.COMPLETED,
                        AgentToolResult(true, "Погода получена")
                    )
                }
            ).run("Привет!")
        }

        assertTrue(firstPrompt.contains("agent.cli_hub | CLI Hub"))
        assertFalse(firstPrompt.contains("agent.current_weather | Погода"))
        assertEquals(1, executed)
        assertEquals(1, report.toolCalls)
        assertEquals(MegaAgentHarness.Phase.COMPLETED, report.phase)
    }

    @Test
    fun shellDateAliasUsesTheRealLocalTimeTool() {
        val timeTool = AgentToolDescriptor(
            id = "agent.current_local_time",
            title = "Текущее местное время",
            description = "Возвращает точное время устройства",
            capabilities = setOf(AgentCapability.ANALYZE_DATA),
            inputSchema = ToolInputSchema(
                listOf(ToolInputField("query", ToolInputType.STRING, required = true, maxLength = 16))
            )
        )
        var routedId: String? = null
        var routedInput: String? = null
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                model = BonsaiHarnessModel { prompt, _ ->
                    when {
                        "Наблюдения host-инструментов:" in prompt -> "Время получено."
                        "Фактические результаты:" in prompt ->
                            """{"action":"final","answer":"Время проверено."}"""
                        else -> """<tool_call>
<function=tool_calls>
<parameter=tool_name>
shell
</parameter>
<parameter=arguments>
{"command":"date"}
</parameter"""
                    }
                },
                tools = listOf(timeTool),
                executeTool = { request ->
                    routedId = request.toolId
                    routedInput = request.input
                    AgentToolExecutionResult(
                        AgentToolExecutionStatus.COMPLETED,
                        AgentToolResult(true, "12:34:56")
                    )
                }
            ).run("Узнай текущее время через shell.")
        }

        assertEquals("agent.current_local_time", routedId)
        assertTrue(routedInput.orEmpty().contains("\"query\""))
        assertTrue(report.observations.single().contains("12:34:56"))
    }

    @Test
    fun deviceControlPromptUsesObservePlanActVerifyAndOnlyCoreTools() {
        val planTool = AgentToolDescriptor(
            id = "agent.plan_task",
            title = "Планирование задачи",
            description = "Планирует от одного до восьми шагов",
            capabilities = setOf(AgentCapability.ANALYZE_DATA),
            inputSchema = ToolInputSchema(
                listOf(ToolInputField("task", ToolInputType.STRING), ToolInputField("steps", ToolInputType.STRING))
            )
        )
        val screenTool = AgentToolDescriptor(
            id = "device.inspect_visible_screen",
            title = "Осмотр экрана",
            description = "Читает видимую иерархию Accessibility",
            capabilities = setOf(AgentCapability.READ_LOCAL_DATA),
            inputSchema = ToolInputSchema(listOf(ToolInputField("query", ToolInputType.STRING, required = false)))
        )
        var prompt = ""
        kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                model = BonsaiHarnessModel { input, _ ->
                    prompt = input
                    """{"action":"final","answer":"Готов помочь."}"""
                },
                tools = listOf(planTool, screenTool),
                executeTool = { error("Для приветствия инструменты не нужны.") }
            ).run("Привет!")
        }
        assertTrue(prompt.contains("device.inspect_visible_screen"))
        assertTrue(prompt.contains("agent.plan_task"))
        assertTrue(prompt.contains("одно конкретное действие через device.perform_android_action"))
        assertTrue(prompt.contains("снова вызови device.inspect_visible_screen"))
        assertTrue(prompt.contains("не является ADB"))
    }

    @Test
    fun ordinaryConversationCanReturnWithoutTools() {
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                BonsaiHarnessModel { _, _ -> "Привет! Рад помочь." },
                emptyList()
            , executeTool = { error("Инструмент не должен вызываться") })
                .run("Привет!")
        }

        assertEquals("Привет! Рад помочь.", report.answer)
        assertEquals(0, report.toolCalls)
        assertFalse(report.observations.isNotEmpty())
    }
    @Test
    fun executesMoreThanTheFormerEightToolStepCeiling() {
        var toolCalls = 0
        var modelCalls = 0
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                model = BonsaiHarnessModel { prompt, _ ->
                    modelCalls++
                    if (modelCalls <= 17) {
                        """{"action":"tool","tool_id":"agent.web_search","capability":"READ_REMOTE_DATA","input":{"query":"unique-query-$modelCalls"}}"""
                    } else {
                        """{"action":"final","answer":"Все 17 действий завершены."}"""
                    }
                },
                tools = listOf(searchTool),
                executeTool = {
                    toolCalls++
                    AgentToolExecutionResult(
                        AgentToolExecutionStatus.COMPLETED,
                        AgentToolResult(true, "Проверка $toolCalls завершена")
                    )
                }
            ).run("Выполни последовательную проверку.")
        }

        assertEquals(17, toolCalls)
        assertEquals(17, report.toolCalls)
        assertEquals(MegaAgentHarness.Phase.COMPLETED, report.phase)
    }

    @Test
    fun broadMemoryRequestReceivesMemoryToolInTheInitialPromptCatalog() {
        val memoryTool = AgentToolDescriptor(
            id = "agent.memory_search",
            title = "Поиск по памяти",
            description = "Ищет по всей локальной истории сообщений",
            capabilities = setOf(AgentCapability.READ_LOCAL_DATA),
            inputSchema = ToolInputSchema(
                listOf(ToolInputField("query", ToolInputType.STRING, required = true, maxLength = 200))
            )
        )
        var initialPrompt = ""
        var modelTurn = 0
        var executed = 0
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                model = BonsaiHarnessModel { prompt, _ ->
                    modelTurn++
                    if (modelTurn == 1) {
                        initialPrompt = prompt
                        """{"action":"tool","tool_id":"agent.memory_search","capability":"READ_LOCAL_DATA","input":{"query":"проверь свою память"}}"""
                    } else if ("Фактические результаты:" in prompt) {
                        """{"action":"final","answer":"Память проверена."}"""
                    } else {
                        """{"action":"final","answer":"Нашёл сохранённые сведения."}"""
                    }
                },
                tools = listOf(memoryTool),
                executeTool = {
                    executed++
                    AgentToolExecutionResult(
                        AgentToolExecutionStatus.COMPLETED,
                        AgentToolResult(true, "Найдены сохранённые сообщения")
                    )
                }
            ).run("Проверь свою память.")
        }

        assertTrue(initialPrompt.contains("agent.memory_search"))
        assertEquals(1, executed)
        assertEquals(1, report.toolCalls)
        assertEquals(MegaAgentHarness.Phase.COMPLETED, report.phase)
    }

    @Test
    fun resolvesFindToolsShortNameToRegisteredCliHubTool() {
        val cliHub = AgentToolDescriptor(
            id = "agent.cli_hub",
            title = "Поиск и загрузка инструментов",
            description = "Ищет доступные инструменты",
            capabilities = setOf(AgentCapability.READ_LOCAL_DATA),
            inputSchema = ToolInputSchema(
                listOf(
                    ToolInputField("command", ToolInputType.STRING, required = true, maxLength = 40),
                    ToolInputField("query", ToolInputType.STRING, required = true, maxLength = 120)
                )
            )
        )
        var executedRequest: com.shev.agent.tools.AgentToolRequest? = null
        var modelTurn = 0
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                BonsaiHarnessModel { prompt, _ ->
                    modelTurn++
                    if (modelTurn == 1) {
                        """{"action":"tool","tool_id":"find_tools","capability":"search","input":{"command":"find_tools","query":"search tools"}}"""
                    } else {
                        """{"action":"final","answer":"Инструменты найдены."}"""
                    }
                },
                listOf(cliHub),
                executeTool = { request ->
                    executedRequest = request
                    AgentToolExecutionResult(
                        AgentToolExecutionStatus.COMPLETED,
                        AgentToolResult(true, "Найден CLI Hub")
                    )
                }
            ).run("Найди доступные инструменты.")
        }

        assertEquals("agent.cli_hub", executedRequest?.toolId)
        assertEquals(AgentCapability.READ_LOCAL_DATA, executedRequest?.capability)
        assertTrue(executedRequest?.input?.contains("\"command\":\"find_tools\"") == true)
        assertEquals(1, report.toolCalls)
    }


    @Test
    fun performanceComplaintRoutesToRealDiagnosticToolsAndRequiresEvidence() {
        fun diagnosticTool(id: String, title: String) = AgentToolDescriptor(
            id = id,
            title = title,
            description = "Проверяет локальный runtime MegaAgent",
            capabilities = setOf(AgentCapability.ANALYZE_DATA),
            inputSchema = ToolInputSchema(
                listOf(ToolInputField("query", ToolInputType.STRING, required = false, maxLength = 100))
            )
        )
        val heal = diagnosticTool("agent.self_heal", "Самодиагностика и восстановление")
        val improve = diagnosticTool("agent.self_improve", "Проверка качества и улучшений")
        var firstPrompt = ""
        var executedId: String? = null
        var modelTurn = 0
        val report = kotlinx.coroutines.runBlocking {
            MegaAgentHarness(
                model = BonsaiHarnessModel { prompt, _ ->
                    modelTurn++
                    if (modelTurn == 1) {
                        firstPrompt = prompt
                        """{"action":"tool","tool_id":"agent.self_heal","capability":"ANALYZE_DATA","input":{"query":"проверь runtime и ошибки генерации"}}"""
                    } else {
                        """{"action":"final","answer":"Диагностика завершена по результатам проверки."}"""
                    }
                },
                tools = listOf(heal, improve),
                executeTool = { request ->
                    executedId = request.toolId
                    AgentToolExecutionResult(
                        AgentToolExecutionStatus.COMPLETED,
                        AgentToolResult(true, "runtime_loaded=true; inference_ready=true; recovery=not_needed")
                    )
                }
            ).run("Почему MegaAgent долго отвечает и зависает? Проведи диагностику.")
        }

        assertTrue(firstPrompt.contains("agent.self_heal"))
        assertTrue(firstPrompt.contains("agent.self_improve"))
        assertEquals("agent.self_heal", executedId)
        assertEquals(1, report.toolCalls)
        assertTrue(report.observations.single().contains("inference_ready=true"))
        assertEquals(MegaAgentHarness.Phase.COMPLETED, report.phase)
    }

}
