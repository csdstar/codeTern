package dev.remotegpt.app.data

import dev.remotegpt.app.HostProfilePolicy
import dev.remotegpt.client.AuthKind
import dev.remotegpt.client.Credential
import dev.remotegpt.client.HostProfile
import java.util.UUID

internal fun HostProfile.credentialIds() = (jumps + endpoint).map { it.credentialId }.toSet()

/** Stage changes just like a restore. An open editor may never overwrite a live secret in place. */
internal fun planProfileEdit(
    current: List<HostProfile>,
    profile: HostProfile,
    input: Map<String, Credential>,
    read: (String) -> Credential,
): RestorePlan {
    val previous = current.find { it.id == profile.id }
    val prior = previous?.let { it.jumps + it.endpoint }.orEmpty().associateBy { it.credentialId }
    val otherIds = current.filter { it.id != profile.id }.flatMapTo(mutableSetOf()) { it.credentialIds() }
    val staged = mutableMapOf<String, Credential>()
    val endpoints = profile.jumps + profile.endpoint
    require(endpoints.map { it.credentialId }.distinct().size == endpoints.size)
    val saved = endpoints.map { endpoint ->
        val id = endpoint.credentialId
        val before = prior[id]
        require(id.isNotBlank() && (before != null || id !in otherIds))
        val raw = input[id]
        // Editing the name or path does not require decrypting the credentials.
        if (raw == null && before?.auth == endpoint.auth && endpoint.auth != AuthKind.INTERACTIVE)
            return@map endpoint

        val clean = HostProfilePolicy.scrubCredential(endpoint.auth, raw ?: Credential())
        if (before != null && before.auth == endpoint.auth) {
            // An explicit replacement can repair an unreadable secret. Never mistake an
            // unavailable one for an unchanged blank value and keep using it on reconnect.
            val existing = try { read(id) } catch (_: Exception) { null }
            if (clean == existing) return@map endpoint
        }
        val savedId = if (before == null) id else UUID.randomUUID().toString()
        if (!HostProfilePolicy.shouldRemoveSecret(endpoint.auth, clean)) staged[savedId] = clean
        endpoint.copy(credentialId = savedId)
    }
    val updated = profile.copy(endpoint = saved.last(), jumps = saved.dropLast(1))
    val retired = prior.keys - otherIds - updated.credentialIds()
    return RestorePlan(listOf(updated), staged, retired, setOfNotNull(previous?.id), 0)
}
