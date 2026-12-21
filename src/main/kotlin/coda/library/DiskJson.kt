// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import org.json.JSONTokener
import java.io.IOException
import java.io.OutputStream
import java.io.Reader
import java.io.Writer
import java.util.Objects

// JSONTokener.nextValue() recurses through array and object constructors.
// Its parser configuration alone doesn't bound this path. Reject deep rows
// before acceptance can depend on the JVM stack size or JIT compilation.
internal class DiskJsonTokener(source: Reader) : JSONTokener(source) {
    private var depth = 0

    override fun nextValue(): Any {
        if (depth >= 128) throw syntaxError("JSON nesting too deep")
        depth++
        return try { super.nextValue() } finally { depth-- }
    }
}

// One tokenizer owns each file. Keep UTF-8 decoding and error handling on
// the original reader, but acquire its lock per chunk instead of per character.
// JSONTokener adds its own BufferedReader unless lookahead is supported.
internal class DiskJsonReader(private val source: Reader) : Reader() {
    private var buffer = CharArray(DEFAULT_BUFFER_SIZE)
    private var cursor = 0
    private var end = 0
    private var marked = -1
    private var lookahead = 0
    private var closed = false

    private fun checkOpen() {
        if (closed) throw IOException("Reader closed")
    }

    private fun refill(): Boolean {
        checkOpen()
        if (marked < 0 || end - marked >= lookahead) {
            marked = -1
            cursor = 0
        } else {
            // more() peeks one character. Only a longer, explicit mark
            // (skipTo) can require retaining more than the ordinary buffer.
            cursor = end - marked
            if (cursor == buffer.size) buffer = buffer.copyOf(minOf(lookahead, buffer.size * 2))
            else if (marked > 0) buffer.copyInto(buffer, 0, marked, end)
            marked = 0
        }
        end = cursor
        val n = source.read(buffer, end, buffer.size - end)
        if (n < 0) return false
        end += n
        return true
    }

    override fun read(): Int = if (cursor < end || refill()) buffer[cursor++].code else -1

    override fun read(chars: CharArray, off: Int, len: Int): Int {
        checkOpen()
        Objects.checkFromIndexSize(off, len, chars.size)
        if (len == 0) return 0
        if (cursor == end && !refill()) return -1
        val size = minOf(len, end - cursor)
        buffer.copyInto(chars, off, cursor, cursor + size)
        cursor += size
        return size
    }

    override fun markSupported() = true

    override fun mark(readAheadLimit: Int) {
        checkOpen()
        require(readAheadLimit >= 0)
        marked = cursor
        lookahead = readAheadLimit
    }

    override fun reset() {
        checkOpen()
        if (marked < 0) throw IOException("Invalid mark")
        cursor = marked
    }

    override fun close() {
        closed = true
        cursor = end
        source.close()
    }
}

// JSONObject.quote writes a character at a time. Each replacement has one
// owner, so buffer those calls locally and serialize the encoded chunks via
// the JDK writer. Never allocate a title-sized temporary character array.
internal class DiskJsonWriter(stream: OutputStream) : Writer() {
    private val encoder = stream.writer(Charsets.UTF_8)
    private val buffer = CharArray(DEFAULT_BUFFER_SIZE)
    private var used = 0

    private fun drain() {
        if (used > 0) {
            encoder.write(buffer, 0, used)
            used = 0
        }
    }

    override fun write(c: Int) {
        if (used == buffer.size) drain()
        buffer[used++] = c.toChar()
    }

    private inline fun appendChunks(offset: Int, length: Int, copy: (Int, Int) -> Unit) {
        var from = offset
        val end = offset + length
        while (from < end) {
            if (used == buffer.size) drain()
            val size = minOf(buffer.size - used, end - from)
            copy(from, from + size)
            used += size
            from += size
        }
    }

    override fun write(str: String, off: Int, len: Int) {
        Objects.checkFromIndexSize(off, len, str.length)
        appendChunks(off, len) { from, end -> str.toCharArray(buffer, used, from, end) }
    }

    override fun write(chars: CharArray, off: Int, len: Int) {
        Objects.checkFromIndexSize(off, len, chars.size)
        appendChunks(off, len) { from, end -> chars.copyInto(buffer, used, from, end) }
    }

    override fun flush() {
        drain()
        encoder.flush()
    }

    override fun close() = encoder.use { drain() }
}

// The tokenizer still decodes scalar values and each nested JSON record. Consume
// the large outer arrays one row at a time and release each row after conversion.
internal inline fun <T> JSONTokener.readItems(initialSize: Int = 16, decode: (Int) -> T): List<T> {
    require(nextClean() == '[')
    if (nextClean() == ']') return emptyList()
    back()
    val items = ArrayList<T>(initialSize)
    while (true) {
        items.add(decode(items.size))
        when (nextClean()) {
            ']' -> return items
            ',' -> Unit
            else -> throw syntaxError("Invalid array")
        }
    }
}

// Field order is unspecified. A repeated array name must not replace data
// already decoded from the same file.
internal inline fun JSONTokener.readFields(decode: (String) -> Unit) {
    require(nextClean() == '{')
    if (nextClean() == '}') return
    back()
    val keys = HashSet<String>()
    while (true) {
        val name = nextValue() as String
        require(keys.add(name) && nextClean() == ':')
        decode(name)
        when (nextClean()) {
            '}' -> return
            ',' -> Unit
            else -> throw syntaxError("Invalid object")
        }
    }
}
