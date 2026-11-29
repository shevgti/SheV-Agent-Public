package com.shev.agent.device

import dev.shantoislam.agenticwebview.api.AgenticBrowserSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

/**
 * Connects Bonsai's host-tool executor to the one user-visible, policy-governed
 * Agentic WebView session. It never exposes the underlying WebView to the model.
 */
object MegaAgentBrowserBridge {
    private val activeSession = MutableStateFlow<AgenticBrowserSession?>(null)

    fun attach(session: AgenticBrowserSession) {
        activeSession.value = session
    }

    fun detach(session: AgenticBrowserSession) {
        if (activeSession.value === session) activeSession.value = null
    }

    suspend fun awaitSession(): AgenticBrowserSession =
        withTimeout(60_000L) { activeSession.filterNotNull().first() }
}
