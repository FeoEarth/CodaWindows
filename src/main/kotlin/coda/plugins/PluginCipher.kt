// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Crypt32Util
import org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** DPAPI is bound to the signed-in Windows profile. JVM host tests explicitly inject a transient key. */
internal class PluginCipher(private val testKey: ByteArray? = null) {
    private fun crypt(scope: String, input: ByteArray, encrypt: Boolean): ByteArray {
        val entropy = ("Coda.Windows/plugin/v1/" + scope).toByteArray()
        if (testKey == null) {
            check(Platform.isWindows()) { "插件存储需要 Windows DPAPI" }
            return if (encrypt) Crypt32Util.cryptProtectData(input, entropy, 1, "Coda", null)
                else Crypt32Util.cryptUnprotectData(input, entropy, 1, null)
        }
        val iv = if (encrypt) SecureRandom().generateSeed(12) else input.copyOf(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
            SecretKeySpec(testKey, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(entropy)
        return if (encrypt) iv + cipher.doFinal(input) else cipher.doFinal(input, 12, input.size - 12)
    }

    fun sealPlugin(scope: String, document: JSONObject) = crypt(scope, document.toString().toByteArray(), true)
    fun openPlugin(scope: String, input: ByteArray) = JSONObject(crypt(scope, input, false).decodeToString())
}

internal fun atomicWrite(file: File, data: ByteArray) {
    val temp = File.createTempFile("coda", ".tmp", file.parentFile)
    try {
        temp.outputStream().use { it.write(data); it.fd.sync() }
        try { Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING) }
        catch (_: AtomicMoveNotSupportedException) { Files.move(temp.toPath(), file.toPath(), REPLACE_EXISTING) }
    } finally { temp.delete() }
}
