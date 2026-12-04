package dev.terminal.runtime.lifecycle

/**
 * Stable leading codes of `IRuntimeStateListener.onOperationError` operation strings. Clients
 * route on these codes and localize them for display, so they must never be user-facing text.
 */
object RuntimeOperations {
    /** `SESSION_CREATE:<runtime>:<storageId>[:<requestId>]` */
    const val SESSION_CREATE = "SESSION_CREATE"
}
