package dev.remotegpt.app

import javax.crypto.KeyGenerator

/** Host-only fixture. Keep a single test key across database reopens in this JVM.
 * The production cipher and Room migrations run unchanged. No Android Keystore is available. */
internal object HistoryTestPlatform {
    private val key by lazy { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }
    fun masterKey() = key
    fun schema(path: String) = checkNotNull(javaClass.getResourceAsStream("/$path"))
}
