// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import com.whl.quickjs.wrapper.QuickJSContext
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal const val QUICKJS_WRAPPER_VERSION = "2.4.0-coda-lx"
internal const val QUICKJS_VERSION = "2026-06-04"

internal class LxWorker(private val prelude: ByteArray) : AutoCloseable {
    @Volatile private var context: QuickJSContext? = null
    @Volatile private var stopped = false
    private val secret = UUID.randomUUID().toString()
    private var events: LxEvents? = null

    fun execute(operation: String, metadata: String, payload: ByteArray, deadlineNs: Long): ByteArray {
        if (stopped || System.nanoTime() >= deadlineNs) throw LxRequestTimeout()

        val batch = LxEvents()
        events = batch
        try {
            if (operation == "load") {
                check(context == null)
                val cx = QuickJSContext(::bridge)
                context = cx
                if (stopped) throw LxDisconnected()
                cx.setExecutionDeadline(deadlineNs)
                cx.evaluate(prelude, "lx-host.js")
                cx.setup(secret, metadata, payload)
                cx.evaluate(payload, "lx-source.js")
            } else {
                val cx = context ?: throw LxDisconnected()
                cx.setExecutionDeadline(deadlineNs)
                cx.dispatch(secret, operation, payload)
            }
            return batch.encode()
        } finally {
            events = null
        }
    }

    private fun bridge(op: String, a: String?, b: String?, c: String?, d: String?): String? {
        fun text(value: String?) = value.orEmpty().take(LxEvents.MAX_CHARS)
        val batch = events ?: throw LxDisconnected()
        when (op) {
            "md5" -> return Hashing.md5Hex(text(a))
            "aesEncrypt" -> return aes(text(a), text(b), text(c), text(d))
            "rsaEncrypt" -> return rsa(text(a), text(b))
            // Script-controlled text never enters platform logging or the IPC batch.
            "console" -> Unit
            "touch" -> if (a == secret) batch.append("touch", "")
            "call" -> if (a == secret) batch.append(text(b), text(c))
            "setTimeout" -> if (a == secret) {
                val id = b?.toDoubleOrNull()?.toInt() ?: 0
                val delay = (c?.toDoubleOrNull() ?: 0.0).coerceIn(0.0, 12_000.0).toLong()
                batch.append("timer", "$id,$delay")
            }
        }
        return null
    }

    fun interrupt() {
        stopped = true
        context?.requestInterrupt()
    }

    override fun close() {
        stopped = true
        context?.close()
        context = null
    }

    companion object {
        private val WHITESPACE = Regex("\\s+")
        private val rsaKeyFactory = ThreadLocal.withInitial { KeyFactory.getInstance("RSA") }
        private val aesCbcCipher = ThreadLocal.withInitial { Cipher.getInstance("AES/CBC/PKCS5Padding") }
        private val aesEcbCipher = ThreadLocal.withInitial { Cipher.getInstance("AES/ECB/NoPadding") }
        private val rsaCipher = ThreadLocal.withInitial { Cipher.getInstance("RSA/ECB/NoPadding") }

        private fun aes(data: String, key: String, iv: String, mode: String): String? = runCatching {
            val decoder = Base64.getDecoder()
            val input = decoder.decode(data)
            val keyBytes = decoder.decode(key)
            val lower = mode.lowercase(Locale.ROOT)
            val cipher = if (lower.contains("cbc")) {
                aesCbcCipher.get().apply {
                    val vector = iv.takeIf { it.isNotEmpty() }?.let { decoder.decode(it) } ?: ByteArray(16)
                    init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(vector))
                }
            } else if (lower.contains("ecb")) {
                aesEcbCipher.get().apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES")) }
            } else return null
            Base64.getEncoder().encodeToString(cipher.doFinal(input))
        }.getOrNull()

        private fun rsa(data: String, publicKey: String): String? = runCatching {
            val input = Base64.getDecoder().decode(data)
            val pkcs1 = publicKey.contains("BEGIN RSA PUBLIC KEY")
            val body = publicKey.replace("-----BEGIN PUBLIC KEY-----", "").replace("-----END PUBLIC KEY-----", "")
                .replace("-----BEGIN RSA PUBLIC KEY-----", "").replace("-----END RSA PUBLIC KEY-----", "")
                .replace(WHITESPACE, "")
            val decoded = Base64.getDecoder().decode(body)
            val key = rsaKeyFactory.get().generatePublic(X509EncodedKeySpec(if (pkcs1) wrapPkcs1(decoded) else decoded)) as RSAPublicKey
            val block = (key.modulus.bitLength() + 7) / 8
            val padded = ByteArray(block)
            val slice = if (input.size > block) input.copyOfRange(input.size - block, input.size) else input
            System.arraycopy(slice, 0, padded, block - slice.size, slice.size)
            val cipher = rsaCipher.get().apply { init(Cipher.ENCRYPT_MODE, key) }
            Base64.getEncoder().encodeToString(cipher.doFinal(padded))
        }.getOrNull()

        private fun wrapPkcs1(pkcs1: ByteArray): ByteArray {
            val algorithm = byteArrayOf(
                0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(),
                0x0d, 0x01, 0x01, 0x01, 0x05, 0x00,
            )
            return der(0x30, algorithm + der(0x03, byteArrayOf(0) + pkcs1))
        }

        private fun der(tag: Int, content: ByteArray): ByteArray {
            val length = content.size
            val encoded = when {
                length < 128 -> byteArrayOf(length.toByte())
                length < 256 -> byteArrayOf(0x81.toByte(), length.toByte())
                else -> byteArrayOf(0x82.toByte(), (length shr 8).toByte(), length.toByte())
            }
            return byteArrayOf(tag.toByte()) + encoded + content
        }
    }
}
