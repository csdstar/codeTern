package dev.remotegpt.app.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.remotegpt.client.HostProfile
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private fun fields(vararg parts: String) = buildString {
    for (part in parts) append(part.length).append(':').append(part)
}

internal fun cacheTag(text: String): String = Base64.getUrlEncoder().withoutPadding()
    .encodeToString(MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()))

/** An offline lookup has no owner and can only read the last active owner of this exact target. */
@ConsistentCopyVisibility
internal data class ConversationScope private constructor(val hostId: String, val target: String, val owner: String?) {
    fun active(source: HistorySourceRow): ConversationScope? {
        if (source.hostId != hostId || source.target != target || source.owner == null ||
            owner != null && owner != source.owner) return null
        return ConversationScope(hostId, target, source.owner)
    }

    companion object {
        fun forProfile(profile: HostProfile, account: String?): ConversationScope {
            val route = (profile.jumps + profile.endpoint).joinToString("") { hop ->
                fields(hop.host, hop.port.toString(), hop.username)
            }
            val target = cacheTag(fields(profile.id, route, profile.codexPath, profile.socketPath))
            val owner = account?.takeIf { it.isNotBlank() }?.let { "history-" + cacheTag(fields(target, it)) }
            return ConversationScope(profile.id, target, owner)
        }
    }
}

// The cache key has an independent lifetime. It is never used to decrypt SSH credentials or drafts.
private const val HISTORY_KEY = "codetern_conversation_cache_v1"

@Synchronized internal fun historyMasterKey(): SecretKey {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(HISTORY_KEY, null) as? SecretKey)?.let { return it }
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        init(KeyGenParameterSpec.Builder(HISTORY_KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        generateKey()
    }
}

/**
 * One Keystore operation unwraps the thread's random data key. Rows remain independently
 * authenticated and patchable without a hardware-backed operation per chunk on every read.
 */
internal class HistoryCipher private constructor(
    private val binding: String,
    private val key: SecretKey,
    val wrappedKey: String,
) {
    fun encrypt(role: String, text: String, index: Int = 0): String {
        val bytes = text.encodeToByteArray()
        return try { seal(key, fields(binding, role, index.toString()), bytes) }
        finally { bytes.fill(0) }
    }

    fun decrypt(role: String, value: String, index: Int = 0): String {
        val bytes = open(key, fields(binding, role, index.toString()), value)
        return try { bytes.decodeToString(throwOnInvalidSequence = true) }
        finally { bytes.fill(0) }
    }

    companion object {
        private val random = SecureRandom()
        private const val NONCE = 12
        private const val TAG = 16

        fun forEntry(master: SecretKey, target: String, space: String, thread: String, wrapped: String?): HistoryCipher {
            val binding = fields("codetern-cache-v1", target, space, thread)
            val aad = fields(binding, "key")
            val bytes = if (wrapped == null) ByteArray(32).also(random::nextBytes) else open(master, aad, wrapped)
            try {
                require(bytes.size == 32)
                return HistoryCipher(binding, SecretKeySpec(bytes, "AES"), wrapped ?: seal(master, aad, bytes))
            } finally { bytes.fill(0) }
        }

        private fun seal(key: SecretKey, aad: String, plain: ByteArray): String {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(aad.encodeToByteArray())
            check(cipher.iv.size == NONCE)
            return Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(plain))
        }

        private fun open(key: SecretKey, aad: String, encoded: String): ByteArray {
            val sealed = Base64.getDecoder().decode(encoded)
            require(sealed.size >= NONCE + TAG)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG * 8, sealed, 0, NONCE))
            cipher.updateAAD(aad.encodeToByteArray())
            return cipher.doFinal(sealed, NONCE, sealed.size - NONCE)
        }
    }
}
