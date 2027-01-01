package dev.remotegpt.client

import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class SshIntegrationTest {
    private fun fixture(): Pair<HostProfile, SshPrompts> {
        assumeTrue(System.getenv("SSH_FIXTURE_PORTS") != null, "Run scripts/ssh_fixture.py --jvm for isolated OpenSSH tests")
        val ports = System.getenv("SSH_FIXTURE_PORTS").split(',').map(String::toInt)
        val endpoints = ports.map { SshEndpoint("127.0.0.1", it, System.getenv("SSH_FIXTURE_USER")) }
        val profile = HostProfile(name = "fixture", endpoint = endpoints.last(), jumps = endpoints.dropLast(1), codexPath = System.getenv("SSH_FIXTURE_CODEX"))
        val prompts = object : SshPrompts {
            override suspend fun credential(id: String) = Credential(privateKey = File(System.getenv("SSH_FIXTURE_KEY")).readText())
            override suspend fun verifyHostKey(host: String, port: Int, algorithm: String, fingerprint: String) = fingerprint == System.getenv("SSH_FIXTURE_FINGERPRINT")
            override suspend fun keyboard(prompt: KeyboardPrompt): List<String> = error("Unexpected keyboard challenge")
        }
        return profile to prompts
    }

    @Test fun `two SSH hops carry official WebSocket proxy and reconnect to same daemon`() = runBlocking {
        val (profile, prompts) = fixture()
        SshConnection.connect(profile, prompts).use { ssh ->
            val info = assertIs<JsonObject>(wireJson.parseToJsonElement(ssh.version()))
            val version = assertNotNull(info.string("appServerVersion"))
            assertTrue(CodexCompatibility.isSupported(version))
            assertEquals(version, CodexCompatibility.versionText(version))
            repeat(2) {
                RpcClient(ProxyTransport(ssh)).use { rpc ->
                    val initialized = rpc.connect()
                    assertNotNull(initialized.string("userAgent"))
                    val reported = CodexCompatibility.reportedServerVersion(initialized)
                    assertEquals(version, CodexCompatibility.versionText(reported))
                    assertNotNull(rpc.request("thread/loaded/list")["data"])
                }
            }
        }
    }

    /** Lose only the correlated success ACK, after the private daemon has already applied the write. */
    private class LostAck(private val wire: MessageTransport) : MessageTransport by wire {
        @Volatile private var requestId: String? = null
        @Volatile var dropped = false
            private set
        var writes = 0
            private set
        private var dropNext = false

        fun arm() {
            check(writes == 1 && requestId == null)
            dropNext = true
        }

        override suspend fun connect(onMessage: (String) -> Unit, onClosed: (Throwable?) -> Unit) =
            wire.connect({ text ->
                val reply = wireJson.parseToJsonElement(text) as JsonObject
                if (requestId != null && reply["id"]?.toString() == requestId &&
                    "method" !in reply && "error" !in reply && reply["result"] is JsonObject) {
                    dropped = true
                } else onMessage(text)
            }, onClosed)

        override fun send(text: String) {
            val request = wireJson.parseToJsonElement(text) as JsonObject
            if (request.string("method") == "thread/settings/update") {
                check(++writes <= 2 && requestId == null)
                if (dropNext) requestId = request.getValue("id").toString()
            }
            wire.send(text)
        }
    }

    @Test fun `lost permission acknowledgement is uncertain and a fresh SSH client reads the applied policy`() = runBlocking {
        val (profile, prompts) = fixture()
        val id = checkNotNull(System.getenv("SSH_FIXTURE_PERMISSION_THREAD"))
        SshConnection.connect(profile, prompts).use { ssh ->
            val lossy = LostAck(ProxyTransport(ssh))
            RpcClient(lossy, timeoutMs = 4_000).use { rpc ->
                rpc.connect()
                val api = CodexApi(rpc)
                // A cold resume may use the daemon defaults instead of the creator's
                // sandbox. Establish and verify a known starting policy before arming.
                api.resumeOrReadEmpty(id)
                api.updatePermissions(id, "on-request", "workspace-write")
                val original = api.resumeOrReadEmpty(id)
                assertEquals("on-request", original.approvalPolicy)
                assertEquals("workspace-write", original.sandboxPolicy)
                lossy.arm()
                val error = assertFailsWith<UncertainDelivery> {
                    api.updatePermissions(id, "untrusted", "read-only")
                }
                assertIs<TimeoutCancellationException>(error.cause)
                assertEquals("thread/settings/update", error.method)
                assertTrue(lossy.dropped)
                assertEquals(2, lossy.writes) // One setup and one tested update, no replay.
            }
        }
        SshConnection.connect(profile, prompts).use { ssh ->
            RpcClient(ProxyTransport(ssh)).use { rpc ->
                rpc.connect()
                val observed = CodexApi(rpc).resumeOrReadEmpty(id)
                assertEquals("untrusted", observed.approvalPolicy)
                assertEquals("read-only", observed.sandboxPolicy)
            }
        }
    }

    @Test fun `missing custom control socket remains distinguishable after SSH proxy exits`() = runBlocking {
        val (profile, prompts) = fixture()
        val socketPath = File(System.getenv("SSH_FIXTURE_ROOT"), "missing ' control.sock").path
        SshConnection.connect(profile.copy(socketPath = socketPath), prompts).use { ssh ->
            RpcClient(ProxyTransport(ssh)).use { rpc ->
                assertFailsWith<SharedSocketUnavailable> { rpc.connect() }
            }
        }
        Unit
    }

    @Test fun `default socket setup probes through SSH without repeating bootstrap`() = runBlocking {
        val (profile, prompts) = fixture()
        val root = File(System.getenv("SSH_FIXTURE_ROOT")).toPath()
        val directory = createTempDirectory(root, "shared-control-").toFile()
        try {
            for (occupied in listOf(false, true)) {
                val calls = directory.resolve("bootstrap-$occupied")
                val missing = directory.resolve("absent socket")
                val wrapper = directory.resolve("codex-$occupied").apply {
                    writeText("""#!/bin/sh
                        |if [ "${'$'}*" = 'app-server daemon bootstrap' ]; then
                        |    printf '%s\n' bootstrap >> ${shellQuote(calls.path)}
                        |    ${if (occupied) "printf '%s\\n' 'app-server control socket is already in use' >&2; exit 1" else "exit 0"}
                        |fi
                        |if [ "${'$'}*" = 'app-server proxy' ] && [ ! -f ${shellQuote(calls.path)} ]; then
                        |    exec ${shellQuote(profile.codexPath)} app-server proxy --sock ${shellQuote(missing.path)}
                        |fi
                        |exec ${shellQuote(profile.codexPath)} "${'$'}@"
                        |""".trimMargin())
                    assertTrue(setExecutable(true))
                }
                SshConnection.connect(profile.copy(codexPath = wrapper.path), prompts).use { ssh ->
                    suspend fun connect(allowBootstrap: Boolean): JsonObject = connectSharedSocket(
                        customSocket = false, allowBootstrap = allowBootstrap,
                        probe = { RpcClient(ProxyTransport(ssh)).use { rpc -> rpc.connect(); rpc.request("thread/loaded/list") } },
                        bootstrap = { ssh.bootstrap() },
                    )
                    assertFailsWith<DaemonNotRunning> { connect(false) }
                    assertFalse(calls.exists())
                    assertNotNull(connect(true)["data"])
                    assertEquals(listOf("bootstrap"), calls.readLines())
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun `SFTP uploads downloads and refuses conflicting edits`() = runBlocking {
        val (profile, prompts) = fixture()
        SshConnection.connect(profile, prompts).use { ssh ->
            val fs = RemoteFiles(ssh)
            val cwd = System.getenv("SSH_FIXTURE_ROOT")
            val path = fs.upload(cwd, "中文.txt", "first".byteInputStream())
            val original = fs.readText(path)
            val saved = fs.saveText(original, "second")
            assertEquals("second", saved.text)
            assertFailsWith<FileConflict> { fs.saveText(original, "stale") }
            val target = ByteArrayOutputStream(); fs.download(path, target)
            assertEquals("second", target.toString())
            assertTrue(fs.list("$cwd/.remote-gpt/attachments").any { it.path == path })
        }
    }

    @Test fun `SFTP creates workspace parents literally and preserves existing contents`() = runBlocking {
        val (profile, prompts) = fixture()
        val root = File(System.getenv("SSH_FIXTURE_ROOT"), "workspace-check")
        val directory = root.resolve("project ' 中文 \$(literal)/nested")
        SshConnection.connect(profile, prompts).use { ssh ->
            val fs = RemoteFiles(ssh)
            fs.ensureDirectory(directory.path)
            assertTrue(directory.isDirectory)
            val sentinel = directory.resolve("keep.txt").apply { writeText("keep") }
            fs.ensureDirectory(directory.path)
            assertEquals("keep", sentinel.readText())
            assertFails { fs.ensureDirectory(sentinel.path) }
            assertFails { fs.ensureDirectory(sentinel.resolve("child").path) }
            assertEquals("keep", sentinel.readText())
            val locked = root.resolve("locked").apply { mkdirs(); setWritable(false, false) }
            try {
                assertFails { fs.ensureDirectory(locked.resolve("child").path) }
                assertFalse(locked.resolve("child").exists())
            } finally { locked.setWritable(true, true) }
            assertFailsWith<IllegalArgumentException> { fs.ensureDirectory("relative/path") }
        }
        Unit
    }

    @Test fun `PTY can run commands and resize without affecting proxy`() = runBlocking {
        val (profile, prompts) = fixture()
        SshConnection.connect(profile, prompts).use { ssh ->
            ssh.terminal().use { terminal ->
                terminal.resize(100, 40)
                terminal.write("printf 'PTY_OK\\n'; exit\r".toByteArray())
                val text = withContext(Dispatchers.IO) { terminal.input.readBytes().decodeToString() }
                assertTrue(text.contains("PTY_OK"))
            }
            assertTrue(ssh.version().contains("running"))
        }
    }

    @Test fun `project PTY starts in quoted directory without typed initialization and still resizes`() = runBlocking {
        val (profile, prompts) = fixture()
        val directory = File(System.getenv("SSH_FIXTURE_ROOT"), "project ' 中文").apply { mkdirs() }
        SshConnection.connect(profile, prompts).use { ssh ->
            ssh.terminal(cwd = directory.path).use { terminal ->
                terminal.resize(100, 40)
                terminal.write("printf '\\n'; pwd; stty size; exit\r".toByteArray())
                val text = withContext(Dispatchers.IO) { terminal.input.readBytes().decodeToString() }
                assertTrue(text.contains(directory.path + "\r\n"), text)
                assertTrue(text.contains("40 100"), text)
                assertFalse(text.contains("cd --"), text)
            }
            ssh.terminal(cwd = directory.resolve("missing").path).use { terminal ->
                val text = withContext(Dispatchers.IO) { terminal.input.readBytes().decodeToString() }
                assertTrue(text.contains("missing"), text)
            }
        }
    }

    @Test fun `encrypted OpenSSH Ed25519 and PEM RSA keys authenticate`() = runBlocking {
        val (profile, prompts) = fixture()
        for (variable in listOf("SSH_FIXTURE_ED25519", "SSH_FIXTURE_RSA")) {
            val encrypted = object : SshPrompts by prompts {
                override suspend fun credential(id: String) = Credential(privateKey = File(System.getenv(variable)).readText(), passphrase = "fixture-only-passphrase")
            }
            SshConnection.connect(profile.copy(jumps = emptyList()), encrypted).use { assertTrue(it.version().contains("running")) }
        }
    }

    @Test fun `wrong private key passphrase never authenticates`() = runBlocking {
        val (profile, prompts) = fixture()
        val encrypted = object : SshPrompts by prompts {
            override suspend fun credential(id: String) = Credential(privateKey = File(System.getenv("SSH_FIXTURE_ED25519")).readText(), passphrase = "wrong")
        }
        assertFails { SshConnection.connect(profile.copy(jumps = emptyList()), encrypted) }
        Unit
    }

    @Test fun `host key rejection aborts before authentication`() = runBlocking {
        val (profile, prompts) = fixture()
        val reject = object : SshPrompts by prompts {
            override suspend fun verifyHostKey(host: String, port: Int, algorithm: String, fingerprint: String) = false
            override suspend fun credential(id: String): Credential = error("Credentials must not be requested after rejected host key")
        }
        assertFails { SshConnection.connect(profile.copy(jumps = emptyList()), reject) }
        Unit
    }
}
