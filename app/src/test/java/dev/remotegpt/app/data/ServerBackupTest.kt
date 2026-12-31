package dev.remotegpt.app.data

import dev.remotegpt.client.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import javax.crypto.AEADBadTagException

class ServerBackupTest {
    private val target = HostProfile(name = "GPU", endpoint = SshEndpoint("gpu.example", 22, "test"),
        jumps = listOf(SshEndpoint("jump.example", 2222, "test", auth = AuthKind.PASSWORD)),
        defaultCwd = "/experiments", socketPath = "/run/daemon")
    private val password by lazy { UUID.randomUUID().toString().toCharArray() }

    @Test fun fullBackupAuthenticatesAndRemapsEveryCredential() {
        val values = mapOf(
            target.endpoint.credentialId to Credential(privateKey = UUID.randomUUID().toString(), passphrase = UUID.randomUUID().toString()),
            target.jumps.single().credentialId to Credential(password = UUID.randomUUID().toString()),
        )
        val file = ServerBackup.encrypt(listOf(target), password, values::getValue)
        assertTrue(ServerBackup.encrypted(file))
        assertFalse(file.decodeToString().contains(target.endpoint.host))
        assertFalse(file.decodeToString().contains(values.getValue(target.endpoint.credentialId).privateKey))
        assertFalse(file.contentEquals(ServerBackup.encrypt(listOf(target), password, values::getValue)))
        val plan = ServerBackup.decode(file, password).plan(emptyList(), overwrite = false)
        val copy = plan.hosts.single()
        assertNotEquals(target.id, copy.id)
        assertEquals(values[target.endpoint.credentialId], plan.secrets[copy.endpoint.credentialId])
        assertEquals(values[target.jumps.single().credentialId], plan.secrets[copy.jumps.single().credentialId])
        assertTrue(plan.secrets.keys.intersect(values.keys).isEmpty())
        assertThrows(AEADBadTagException::class.java) { ServerBackup.decode(file, UUID.randomUUID().toString().toCharArray()) }
        file[file.lastIndex] = (file.last().toInt() xor 1).toByte()
        assertThrows(AEADBadTagException::class.java) { ServerBackup.decode(file, password) }
    }

    @Test fun plainImportDeduplicatesAndOnlyOverwritesAnUnambiguousRoute() {
        val other = target.copy(endpoint = target.endpoint.copy(port = 23))
        val data = ServerBackup.decode(HostProfileBackup.encode(listOf(target, target, other)), null)
        assertEquals(listOf(23), data.plan(listOf(target), false).hosts.map { it.endpoint.port })
        val existing = target.copy(defaultCwd = "/old")
        val plan = data.plan(listOf(existing), true)
        assertTrue(plan.secrets.isEmpty())
        assertEquals(target, plan.hosts.single { it.id == target.id })
        assertEquals(2, plan.hosts.size)
        assertTrue(plan.retiredIds.isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            data.plan(listOf(existing, existing.copy(id = "second")), true)
        }
    }

    @Test fun encryptedOverwriteStagesFreshIdsAndPreservesMissingCredentials() {
        val backup = ServerBackup.encrypt(listOf(target), password) {
            if (it == target.endpoint.credentialId) Credential(privateKey = UUID.randomUUID().toString()) else Credential()
        }
        val restored = ServerBackup.decode(backup, password)
        assertTrue(restored.plan(listOf(target), false).hosts.isEmpty())
        val plan = restored.plan(listOf(target), true)
        val host = plan.hosts.single()
        assertEquals(target.id, host.id)
        assertEquals(target.jumps, host.jumps)
        assertNotEquals(target.endpoint.credentialId, host.endpoint.credentialId)
        assertEquals(setOf(target.endpoint.credentialId), plan.retiredIds)
    }
}
