package dev.remotegpt.client

private val activeWriter = Regex("""\balready has an active writer\b""", RegexOption.IGNORE_CASE)

/** The app server may wrap a writer lock failure in a thread-store conflict. */
fun RpcException.isThreadWriterConflict(): Boolean {
    val rpcMethod = method ?: return false
    if (!rpcMethod.startsWith("thread/") && !rpcMethod.startsWith("turn/")) return false
    val detail = message ?: return false
    return activeWriter.containsMatchIn(detail)
}

private val missingProvider = Regex("""failed to load configuration: Model provider `[^`\r\n]+` not found""")

internal fun String.isProviderRejection() = this == "modelProviderMismatch" || this == "modelProviderNotConfigured"

/** Provider rejection leaves the saved history readable even without a live subscription. */
fun RpcException.isThreadProviderConflict(): Boolean {
    if (code != -32600) return false
    if (method !in setOf("thread/resume", "turn/start", "turn/steer", "thread/queue/add")) return false
    if (errorType?.isProviderRejection() == true) return true
    if (method != "thread/resume") return false
    val detail = message?.trim().orEmpty()
    return missingProvider.matches(detail) || detail.startsWith("This chat uses model provider ") &&
        "which is no longer configured" in detail
}

fun RpcException.requiresReadOnlyAccess() = isThreadWriterConflict() || isThreadProviderConflict()
