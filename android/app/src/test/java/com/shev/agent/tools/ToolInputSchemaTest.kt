package com.shev.agent.tools

import com.google.gson.Gson
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolInputSchemaTest {
    @Test
    fun acceptsTheWorkspaceFileToolPayloadLimit() {
        val maxLength = ToolInputField.MAX_ALLOWED_LENGTH
        val schema = ToolInputSchema(
            listOf(ToolInputField("content", ToolInputType.STRING, maxLength = maxLength))
        )
        val input = Gson().toJson(mapOf("content" to "x".repeat(maxLength)))

        assertTrue(schema.validate(input).accepted)
    }

    @Test
    fun rejectsFieldLimitsAboveTheSupportedMaximum() {
        val failure = runCatching {
            ToolInputField(
                "content",
                ToolInputType.STRING,
                maxLength = ToolInputField.MAX_ALLOWED_LENGTH + 1
            )
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
    }
}
