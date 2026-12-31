package dev.remotegpt.app.data

import dev.remotegpt.client.*
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ProfileEditTest {
    private val target = SshEndpoint("node.invalid", username = "user", auth = AuthKind.PRIVATE_KEY)
    private val hop = SshEndpoint("via.invalid", username = "test", auth = AuthKind.PASSWORD)
    private val profile = HostProfile(name = "Server", endpoint = target, jumps = listOf(hop))
    private val old = mapOf(target.credentialId to Credential(privateKey = UUID.randomUUID().toString()),
        hop.credentialId to Credential(password = UUID.randomUUID().toString()))

    @Test fun editRollsBackOnlyNewReferencesEvenWhenAWriteFailsPartway() = runBlocking {
        val incoming = old.mapValues { Credential(UUID.randomUUID().toString(), UUID.randomUUID().toString()) }
        val storage = old.toMutableMap()
        val plan = planProfileEdit(listOf(profile), profile, incoming, storage::getValue)
        val updated = plan.hosts.single()
        assertEquals(profile.id, updated.id)
        assertEquals(old.keys, plan.retiredIds)
        assertTrue(plan.secrets.keys.none(old::containsKey))
        assertTrue(plan.secrets.getValue(updated.endpoint.credentialId).password.isEmpty())
        assertTrue(plan.secrets.getValue(updated.jumps.single().credentialId).privateKey.isEmpty())
        for (failAt in listOf(2, 3)) {
            var writes = 0
            try {
                plan.commit({ id, secret ->
                    storage[id] = secret
                    if (++writes == failAt) error("simulated secret store failure")
                }, storage::remove) { error("simulated database failure") }
                fail()
            } catch (_: IllegalStateException) { }
            assertEquals(old, storage)
        }
        assertTrue(plan.commit({ id, value -> storage[id] = value }, storage::remove) {
            assertTrue(old.all { (key, value) -> storage[key] == value })
        })
        assertEquals(plan.secrets, storage)
    }

    @Test fun renameAndUnmodifiedEditsKeepCredentialsAndConnectionsIntact() {
        val renamed = profile.copy(name = "Other")
        val noSecrets = planProfileEdit(listOf(profile), renamed, emptyMap()) { error("metadata-only edit") }
        assertEquals(renamed, noSecrets.hosts.single())
        val same = planProfileEdit(listOf(profile), renamed, old, old::getValue)
        assertEquals(renamed, same.hosts.single())
        assertTrue(same.retiredIds.isEmpty() && same.secrets.isEmpty())
        val created = planProfileEdit(emptyList(), profile, old) { error("new ID") }
        assertEquals(profile, created.hosts.single())
        assertEquals(old, created.secrets)
    }

    @Test fun blankOrInteractiveCredentialsRetireOnlyUnreferencedSecrets() {
        val other = profile.copy(id = UUID.randomUUID().toString(), jumps = emptyList())
        val edited = profile.copy(endpoint = target.copy(auth = AuthKind.INTERACTIVE))
        val plan = planProfileEdit(listOf(profile, other), edited,
            mapOf(hop.credentialId to Credential()), old::getValue)
        assertEquals(setOf(hop.credentialId), plan.retiredIds)
        assertTrue(plan.secrets.isEmpty())
        assertFalse(plan.hosts.single().credentialIds().any(old::containsKey))
    }

    @Test fun unopenedSecretsAreNeverImplicitlyAttachedToAnotherProfile() {
        val duplicate = profile.copy(id = UUID.randomUUID().toString())
        assertThrows(IllegalArgumentException::class.java) {
            planProfileEdit(listOf(profile), duplicate, emptyMap(), old::getValue)
        }
    }
}
