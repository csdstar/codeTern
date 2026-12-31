package dev.remotegpt.client

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import kotlin.test.*

class SharedSocketTest {
    @Test fun `a healthy listener wins even when setup was requested`() = runTest {
        for (custom in listOf(false, true)) {
            val connected = connectSharedSocket(custom, allowBootstrap = true, probe = { "connected" },
                bootstrap = { fail("A healthy listener needs no bootstrap") })
            assertEquals("connected", connected)
        }
    }

    @Test fun `only a confirmed missing default socket offers setup`() = runTest {
        suspend fun probe(): Unit = throw SharedSocketUnavailable()
        assertFailsWith<DaemonNotRunning> {
            connectSharedSocket(customSocket = false, allowBootstrap = false, probe = ::probe,
                bootstrap = { fail("Setup requires confirmation") })
        }
        assertFailsWith<SharedSocketUnavailable> {
            connectSharedSocket(customSocket = true, allowBootstrap = true, probe = ::probe,
                bootstrap = { fail("Setup cannot start a custom socket") })
        }
        for (error in listOf(RpcException(-32600, "initialize rejected"), UnsupportedServer("old version"),
            SharedSocketAccessDenied(), ClientStateException(ClientErrorCode.PROXY_CONNECT_FAILED, "WebSocket upgrade failed"))) {
            assertSame(error, assertFailsWith<Exception> {
                connectSharedSocket(customSocket = false, allowBootstrap = true, probe = { throw error },
                    bootstrap = { fail("An unclassified handshake failure does not authorize setup") })
            })
        }
    }

    @Test fun `bootstrap and occupied socket both recheck the socket once`() = runTest {
        for (occupied in listOf(false, true)) {
            val calls = mutableListOf<String>()
            val connected = connectSharedSocket(customSocket = false, allowBootstrap = true, probe = {
                calls += "probe"
                if (calls.size == 1) throw SharedSocketUnavailable()
                "connected"
            }, bootstrap = {
                calls += "bootstrap"
                if (occupied) throw SharedSocketInUse()
            })
            assertEquals("connected", connected)
            assertEquals(listOf("probe", "bootstrap", "probe"), calls)
        }
    }

    @Test fun `failed recheck does not request bootstrap again`() = runTest {
        for (occupied in listOf(false, true)) {
            var probes = 0
            val error = assertFailsWith<Exception> {
                connectSharedSocket(customSocket = false, allowBootstrap = true, probe = {
                    probes++
                    throw SharedSocketUnavailable()
                }, bootstrap = { if (occupied) throw SharedSocketInUse() })
            }
            if (occupied) assertIs<SharedSocketInUse>(error) else assertIs<SharedSocketNotReady>(error)
            assertEquals(4, probes)
        }
    }

    @Test fun `listener may become reachable shortly after setup without another bootstrap`() = runTest {
        var probes = 0
        var starts = 0
        val connection = connectSharedSocket(customSocket = false, allowBootstrap = true, probe = {
            if (++probes < 4) throw SharedSocketUnavailable()
            "connected"
        }, bootstrap = { starts++ })
        assertEquals("connected", connection)
        assertEquals(1, starts)
        assertEquals(4, probes)
    }

    @Test fun `initialize validates Codex zero x versions including the 0 180 prerelease`() {
        val response = buildJsonObject { put("userAgent", "remote_gpt_android/0.180.0-alpha.5.1 (Linux; x86_64)") }
        val reported = CodexCompatibility.reportedServerVersion(response)
        assertTrue(CodexCompatibility.isSupported(reported))
        assertEquals("0.180.0-alpha.5.1", CodexCompatibility.versionText(reported))
        assertTrue(CodexCompatibility.isSupported("0.180.0"))
        assertTrue(CodexCompatibility.isSupported("codex-cli 0.164.0"))
        assertFalse(CodexCompatibility.isSupported("0.163.99"))
        assertFalse(CodexCompatibility.isSupported("1.0.0"))
        assertFalse(CodexCompatibility.isSupported("0.99999999999.0"))
        assertFalse(CodexCompatibility.isSupported(null))

        val dedicated = buildJsonObject {
            put("appServerVersion", "0.180.0")
            put("userAgent", "Codex Desktop")
        }
        assertEquals("0.180.0", CodexCompatibility.reportedServerVersion(dedicated))
    }
}
