package dev.remotegpt.client

import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SharedSocketTransportTest {
    @Test fun `proxy defaults to the shared socket and quotes custom executable and socket`() {
        assertEquals("exec -- 'codex' app-server proxy", proxyCommand("codex", ""))
        assertEquals("exec -- 'codex' app-server proxy", proxyCommand("codex", " \t "))
        assertEquals(
            """exec -- '/opt/Codex CLI/codex' app-server proxy --sock '/tmp/Team'"'"'s socket; $(literal)'""",
            proxyCommand("/opt/Codex CLI/codex", "/tmp/Team's socket; $(literal)"),
        )
    }

    @Test fun `Codex proxy identifies missing and refused socket causes`() {
        listOf(
            "No such file or directory (os error 2)",
            "Connection refused (os error 111)",
            "Connection refused (os error 61)",
            "没有那个文件或目录 (os error 2)",
            "拒绝连接 (os error 111)",
        ).forEach { cause ->
            val stderr = "Error: failed to connect to socket at /private/shared.sock\n\nCaused by:\n    $cause\n"
            assertEquals(SharedSocketFailure.UNAVAILABLE, drainSocketDiagnostics(stderr.byteInputStream()))
        }
        assertNull(drainSocketDiagnostics("ssh: Connection refused (os error 111)".byteInputStream()))
        assertNull(drainSocketDiagnostics("sh: permission denied (os error 13)".byteInputStream()))
        for (cause in listOf("Permission denied (os error 13)", "权限不够 (os error 13)", "Operation not permitted (os error 1)")) {
            val stderr = "Error: failed to connect to socket at /private/shared.sock\nCaused by:\n$cause"
            assertEquals(SharedSocketFailure.ACCESS_DENIED, drainSocketDiagnostics(stderr.byteInputStream()))
        }
    }

    @Test fun `diagnostics keep occupied precedence after long notices and split reads`() {
        val stderr = (
            "shell banner " + "x".repeat(24_000) + "\n" +
                "Error: failed to connect to socket at /private/shared.sock\nConnection refused (os error 111)\n" +
                "Error: app-server control socket is already in use at /private/shared.sock"
        ).toByteArray()
        val input = object : ByteArrayInputStream(stderr) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                super.read(bytes, offset, minOf(length, 3))
        }
        val reported = mutableListOf<SharedSocketFailure>()
        val failure = drainSocketDiagnostics(input, onFailure = reported::add)
        assertEquals(listOf(SharedSocketFailure.UNAVAILABLE, SharedSocketFailure.IN_USE), reported)
        assertEquals(SharedSocketFailure.IN_USE, failure)
        assertEquals("shared_socket_in_use", connectionDiagnostic(failure?.exception()))
        assertEquals("shared_socket_unavailable", connectionDiagnostic(SharedSocketUnavailable()))
    }
}
