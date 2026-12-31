package dev.remotegpt.client

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Bounded reads also work on Android 10, where InputStream.readNBytes is unavailable. */
fun readLimited(input: InputStream, limit: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val bytes = ByteArray(8192)
    while (true) {
        val count = input.read(bytes, 0, minOf(bytes.size, limit - output.size() + 1))
        if (count < 0) return output.toByteArray()
        if (output.size() + count > limit) {
            throw ClientArgumentException(ClientErrorCode.OUTPUT_LIMIT_EXCEEDED, "File or output exceeds size limit")
        }
        output.write(bytes, 0, count)
    }
}
