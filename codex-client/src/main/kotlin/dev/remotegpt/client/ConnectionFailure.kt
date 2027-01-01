package dev.remotegpt.client

import java.io.InputStream

/** Fixed diagnostic categories: never include server messages, addresses or credentials. */
enum class ClientErrorCode {
    INVALID_SSH_ENDPOINT,
    MISSING_PRIVATE_KEY,
    PROXY_CONNECT_FAILED,
    CONNECTION_CLOSED,
    REQUEST_EXPIRED,
    UNSUPPORTED_APPROVAL,
    APPROVAL_ALREADY_SUBMITTED,
    UNSUPPORTED_QUESTION,
    INCOMPLETE_ANSWERS,
    INVALID_OPTION_ANSWER,
    ANSWER_ALREADY_SUBMITTED,
    THREAD_ID_MISMATCH,
    INVALID_REMOTE_DIRECTORY,
    PATH_OCCUPIED_BY_FILE,
    TEXT_TOO_LARGE_TO_EDIT,
    NOT_EDITABLE_TEXT,
    UNSUPPORTED_TEXT_ENCODING,
    TEXT_EXCEEDS_SAVE_LIMIT,
    PREVIEW_TOO_LARGE,
    REPEATED_MODEL_CURSOR,
    OUTPUT_LIMIT_EXCEEDED,
}

class ClientArgumentException(val code: ClientErrorCode, message: String) : IllegalArgumentException(message)
class ClientStateException(val code: ClientErrorCode, message: String) : IllegalStateException(message)

class EventBacklog : Exception("Client event backlog exceeded; resynchronizing session.")
class ProxyClosed(val code: Int, val remote: Boolean, val heartbeat: Boolean) : Exception("Proxy WebSocket closed ($code)")
class HostKeyRejected : Exception("Host key fingerprint was not trusted.")
class DaemonNotRunning : Exception("Codex App Server daemon is not running.")
class SharedSocketUnavailable : Exception("The Codex App Server control socket is missing or refused the connection.")
class SharedSocketAccessDenied : Exception("The SSH user cannot access the Codex App Server control socket.")
class SharedSocketNotReady : Exception("The Codex App Server control socket did not become reachable after setup.")
class SharedSocketInUse : Exception("The Codex App Server control socket is already in use.")
class RemoteCommandFailed : Exception("Remote Codex command exited with an error.")
class SshHandshakeReset(cause: Throwable) : java.io.IOException("Connection reset before SSH host verification", cause)

internal fun isConnectionReset(error: Throwable) =
    generateSequence(error) { it.cause }.take(8).any {
        it is java.net.SocketException && (it.message.orEmpty().contains("connection reset", true) ||
            it.message.orEmpty().contains("ECONNRESET", true))
    }

class RemoteCommandTimeout : Exception("Remote Codex command timed out.")

internal enum class SharedSocketFailure {
    UNAVAILABLE, IN_USE, ACCESS_DENIED;

    fun exception(): Exception = when (this) {
        UNAVAILABLE -> SharedSocketUnavailable()
        IN_USE -> SharedSocketInUse()
        ACCESS_DENIED -> SharedSocketAccessDenied()
    }
}

/** Drain the SSH stream while retaining only fixed categories and the current bounded line. */
internal fun drainSocketDiagnostics(
    input: InputStream,
    classify: Boolean = true,
    onFailure: (SharedSocketFailure) -> Unit = {},
): SharedSocketFailure? {
    val buffer = ByteArray(4096)
    val line = if (classify) StringBuilder() else null
    var connectingToSocket = false
    var failure: SharedSocketFailure? = null

    fun finishLine() {
        val text = line?.toString()?.trim().orEmpty()
        val previous = failure
        if (text.contains("failed to connect to socket", ignoreCase = true)) connectingToSocket = true
        if (text.contains("app-server control socket is already in use", ignoreCase = true)) {
            failure = SharedSocketFailure.IN_USE
        } else if (connectingToSocket && failure == null) {
            failure = when {
                text.startsWith("Connection refused (os error ", ignoreCase = true) ||
                    text.endsWith("(os error 2)", ignoreCase = true) ||
                    text.endsWith("(os error 111)", ignoreCase = true) ||
                    text.endsWith("(os error 61)", ignoreCase = true) -> SharedSocketFailure.UNAVAILABLE
                text.endsWith("(os error 13)", ignoreCase = true) ||
                    text.endsWith("(os error 1)", ignoreCase = true) -> SharedSocketFailure.ACCESS_DENIED
                else -> null
            }
        }
        failure?.takeUnless { it == previous }?.let(onFailure)
        line?.setLength(0)
    }

    while (true) {
        val size = input.read(buffer)
        if (size < 0) break
        if (line == null) continue
        for (index in 0 until size) {
            val char = (buffer[index].toInt() and 0xff).toChar()
            if (char == '\n') finishLine()
            else if (line.length < 2048) line.append(char)
        }
    }
    if (!line.isNullOrEmpty()) finishLine()
    return failure
}

fun connectionDiagnostic(error: Throwable?): String {
    val causes = generateSequence(error) { it.cause }.take(8).toList()
    val proxy = causes.filterIsInstance<ProxyClosed>().firstOrNull()
    return when {
        causes.any { it is EventBacklog } -> "event_backlog"
        causes.any { it is HostKeyRejected } -> "host_key_rejected"
        causes.any { it is SshHandshakeReset } -> "ssh_handshake_reset"
        causes.any { it is UnsupportedServer } -> "incompatible_version"
        causes.any { it is SharedSocketInUse } -> "shared_socket_in_use"
        causes.any { it is SharedSocketUnavailable } -> "shared_socket_unavailable"
        causes.any { it is SharedSocketAccessDenied } -> "shared_socket_access_denied"
        causes.any { it is SharedSocketNotReady } -> "shared_socket_not_ready"
        causes.any { it is DaemonNotRunning } -> "daemon_not_running"
        causes.any { it.javaClass.simpleName == "UserAuthException" } -> "ssh_authentication"
        proxy != null -> "websocket_close code=${proxy.code} remote=${proxy.remote} heartbeat=${proxy.heartbeat}"
        causes.any { it is RemoteCommandFailed } -> "remote_command_failed"
        causes.any { it is RemoteCommandTimeout || it is java.net.SocketTimeoutException || it is kotlinx.coroutines.TimeoutCancellationException } -> "timeout"
        causes.any { it.javaClass.simpleName == "TransportException" } -> "ssh_transport"
        causes.any { it is kotlinx.serialization.SerializationException } -> "protocol_decode"
        error == null -> "closed"
        else -> error.javaClass.simpleName
    }
}

enum class RestoreFailure { WRITER, NETWORK, SERVER, MISSING, PROVIDER, PROTOCOL, OTHER }

fun restoreFailure(error: Throwable): RestoreFailure {
    val causes = generateSequence(error) { it.cause }.take(8).toList()
    val rpc = causes.filterIsInstance<RpcException>().firstOrNull()
    val message = rpc?.message.orEmpty().lowercase()
    return when {
        causes.any { it is ThreadUnavailable } -> RestoreFailure.MISSING
        rpc?.isThreadWriterConflict() == true -> RestoreFailure.WRITER
        rpc?.method == "thread/resume" && "uses model provider" in message &&
            "no longer configured" in message -> RestoreFailure.PROVIDER
        rpc != null && ("thread not found" in message || "thread does not exist" in message ||
            "no rollout found for thread" in message || "thread has been deleted" in message) -> RestoreFailure.MISSING
        causes.any { it is UnsupportedServer || it is kotlinx.serialization.SerializationException ||
            it is ClientStateException && it.code == ClientErrorCode.THREAD_ID_MISMATCH } ||
            rpc?.code in setOf(-32600, -32601, -32602, -32700) -> RestoreFailure.PROTOCOL
        causes.any { it is SharedSocketUnavailable || it is SharedSocketAccessDenied ||
            it is SharedSocketInUse || it is SharedSocketNotReady ||
            it is DaemonNotRunning || it is RemoteCommandFailed || it is RemoteCommandTimeout ||
            it is ClientStateException && it.code == ClientErrorCode.PROXY_CONNECT_FAILED } -> RestoreFailure.SERVER
        causes.any { it is java.io.IOException || it is ProxyClosed || it is kotlinx.coroutines.TimeoutCancellationException ||
            it is ClientStateException && it.code == ClientErrorCode.CONNECTION_CLOSED ||
            it.javaClass.simpleName in setOf("TransportException", "UserAuthException") } -> RestoreFailure.NETWORK
        else -> RestoreFailure.OTHER
    }
}
