// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import org.json.JSONObject
import org.json.JSONTokener
import java.io.OutputStream
import java.io.Writer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

private const val MAX_CATALOG_BYTES = 128L * 1024 * 1024

internal fun Path.readJson() = readLibraryDocument { JSONObject(it) }

internal fun <T> Path.readLibraryDocument(decode: (JSONTokener) -> T): T {
    require(Files.size(this) <= MAX_CATALOG_BYTES) { "资料库文件过大" }
    return try { DiskJsonReader(Files.newBufferedReader(this)).use { decode(DiskJsonTokener(it)) } }
    catch (_: StackOverflowError) { error("资料库层级过深") }
}

// Count encoded UTF-8 bytes. Closing the writer finishes the encoder without
// closing the underlying file channel, which must be flushed before replacing.
private class CatalogOutput(private val target: OutputStream, private var remaining: Long) : OutputStream() {
    private fun reserve(size: Int) {
        require(size <= remaining) { "资料库文件过大" }
        remaining -= size
    }

    override fun write(b: Int) {
        reserve(1)
        target.write(b)
    }

    override fun write(bytes: ByteArray, off: Int, len: Int) {
        reserve(len)
        target.write(bytes, off, len)
    }
}

internal fun Path.writeCatalog(catalog: Catalog, limit: Long = MAX_CATALOG_BYTES) =
    writeLibraryDocument(limit, catalog::writeJson)

internal fun Path.writeLibraryDocument(limit: Long = MAX_CATALOG_BYTES, write: (Writer) -> Unit) = atomicReplace { temp ->
    FileChannel.open(temp, StandardOpenOption.WRITE).use { channel ->
        val bytes = CatalogOutput(Channels.newOutputStream(channel), limit)
        DiskJsonWriter(bytes).use(write)
        channel.force(true)
    }
}
