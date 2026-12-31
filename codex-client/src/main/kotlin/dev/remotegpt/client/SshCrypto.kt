package dev.remotegpt.client

import net.schmizz.sshj.Config
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.common.SecurityUtils
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.Security

/** Android's stripped BC provider lacks the algorithms required by SSHJ. */
internal object SshCrypto {
    private var configured = false

    private val allowedKex = setOf(
        "curve25519-sha256",
        "curve25519-sha256@libssh.org",
        "ecdh-sha2-nistp256",
        "ecdh-sha2-nistp384",
        "ecdh-sha2-nistp521",
        "diffie-hellman-group16-sha512",
        "diffie-hellman-group18-sha512",
        "diffie-hellman-group14-sha256",
        "diffie-hellman-group-exchange-sha256",
        "ext-info-c",
        "kex-strict-c-v00@openssh.com",
    )

    private val allowedCiphers = setOf(
        "chacha20-poly1305@openssh.com",
        "aes256-gcm@openssh.com",
        "aes128-gcm@openssh.com",
        "aes256-ctr",
        "aes192-ctr",
        "aes128-ctr",
    )

    private val allowedMacs = setOf(
        "hmac-sha2-256-etm@openssh.com",
        "hmac-sha2-512-etm@openssh.com",
        "hmac-sha2-256",
        "hmac-sha2-512",
    )

    private val allowedKeyAlgorithms = setOf(
        "ssh-ed25519",
        "ssh-ed25519-cert-v01@openssh.com",
        "ecdsa-sha2-nistp256",
        "ecdsa-sha2-nistp384",
        "ecdsa-sha2-nistp521",
        "ecdsa-sha2-nistp256-cert-v01@openssh.com",
        "ecdsa-sha2-nistp384-cert-v01@openssh.com",
        "ecdsa-sha2-nistp521-cert-v01@openssh.com",
        "rsa-sha2-512",
        "rsa-sha2-256",
        "rsa-sha2-512-cert-v01@openssh.com",
        "rsa-sha2-256-cert-v01@openssh.com",
    )

    @Synchronized fun configure() {
        if (configured) return
        val existing = Security.getProvider("BC")
        if (existing?.javaClass?.name?.startsWith("com.android.") == true) Security.removeProvider("BC")
        if (Security.getProvider("BC") == null) Security.addProvider(BouncyCastleProvider())
        SecurityUtils.setSecurityProvider("BC")
        configured = true
    }

    /** Restricts SSHJ negotiation to modern KEX, AEAD/CTR ciphers, SHA-2 MACs, and SHA-2/EdDSA host/user signatures. */
    fun hardenedConfig(): Config {
        configure()
        return DefaultConfig().apply {
            keyExchangeFactories = keyExchangeFactories.filter { it.name in allowedKex }
            cipherFactories = cipherFactories.filter { it.name in allowedCiphers }
            macFactories = macFactories.filter { it.name in allowedMacs }
            keyAlgorithms = keyAlgorithms.filter { it.name in allowedKeyAlgorithms }
        }
    }
}
