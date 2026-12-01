package com.shev.agent.model

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shev.agent.AgentCapability
import com.shev.agent.tools.AgentToolDescriptor
import com.shev.agent.tools.AgentToolExecutionResult
import com.shev.agent.tools.AgentToolExecutionStatus
import com.shev.agent.tools.AgentToolResult
import com.shev.agent.tools.ToolInputField
import com.shev.agent.tools.ToolInputSchema
import com.shev.agent.tools.ToolInputType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs the pinned 4B GGUF through the same ARM64 JNI runtime shipped in the APK,
 * then verifies that the real model can select and complete a host tool.
 *
 * This test intentionally downloads the pinned model once in CI; a fake model is
 * not accepted as evidence that MegaAgent's on-device execution loop works.
 */
@RunWith(AndroidJUnit4::class)
class BonsaiAgentInferenceSmokeTest {
    @Test(timeout = 1_800_000L)
    fun realBonsaiAnswersAndExecutesARegisteredHostTool() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val installer = BonsaiInstallManager(context)
        val modelFile = runBlocking { installer.installModel() }
        assertTrue("The APK must contain the native ARM64 Bonsai runtime.", runBlocking { installer.isRuntimeInstalled() })

        val backend = BonsaiNativeBackend.load(
            runtimeLibDirectory = installer.installedRuntimeLibDirectory(),
            modelFile = modelFile,
            contextSize = 4096
        )
        try {
            val answer = backend.generate(
                "Сколько будет 2 + 2? Ответь только числом.",
                48
            )
            assertTrue("The real Bonsai model must answer a simple factual calculation: $answer", answer.contains("4"))

            val tool = AgentToolDescriptor(
                id = "agent.current_local_time",
                title = "Текущее местное время",
                description = "Возвращает фактическое местное время устройства.",
                capabilities = setOf(AgentCapability.ANALYZE_DATA),
                inputSchema = ToolInputSchema(
                    listOf(
                        ToolInputField(
                            "query",
                            ToolInputType.STRING,
                            required = true,
                            maxLength = 8,
                            allowedValues = setOf("now")
                        )
                    )
                )
            )
            var executed = 0
            val report = runBlocking {
                MegaAgentHarness(
                    model = backend,
                    tools = listOf(tool),
                    executeTool = { request ->
                        assertEquals("agent.current_local_time", request.toolId)
                        assertEquals(AgentCapability.ANALYZE_DATA, request.capability)
                        executed++
                        AgentToolExecutionResult(
                            AgentToolExecutionStatus.COMPLETED,
                            AgentToolResult(true, "HOST_TOOL_PROOF_7F3A")
                        )
                    },
                    limits = MegaAgentHarness.Limits(
                        maxModelCalls = 8,
                        maxToolSteps = 2,
                        maxTokensPerCall = 256
                    )
                ).run(
                    "Выполни задачу через доступный инструмент agent.current_local_time. " +
                        "Вызови его с параметром query=now. Не выдумывай время. " +
                        "После выполнения сообщи точный результат инструмента."
                )
            }

            assertEquals("The real model must call the registered host tool exactly once.", 1, executed)
            assertEquals(1, report.toolCalls)
            assertEquals(MegaAgentHarness.Phase.COMPLETED, report.phase)
            assertTrue(report.observations.single().contains("HOST_TOOL_PROOF_7F3A"))
            assertTrue(
                "The final answer must be grounded in the host tool result: ${report.answer}",
                report.answer.contains("HOST_TOOL_PROOF_7F3A")
            )
        } finally {
            backend.close()
        }
    }
}
