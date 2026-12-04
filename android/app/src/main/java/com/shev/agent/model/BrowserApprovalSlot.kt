package com.shev.agent.model

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns the single native browser-approval dialog slot.
 * Requests that cannot acquire the slot must fail closed instead of replacing visible consent UI.
 */
internal class BrowserApprovalSlot {
    private val inFlight = AtomicBoolean(false)

    fun tryAcquire(): Boolean = inFlight.compareAndSet(false, true)

    fun release() {
        inFlight.set(false)
    }
}
