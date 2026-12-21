// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import org.json.JSONArray
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.util.UUID
import kotlin.concurrent.thread

/** One listener per data directory. The private rendezvous file is separate from the
 * lock since Windows denies reads of a locked byte range even in the owning JVM. */
internal class SingleInstance(private val dir: Path) : AutoCloseable {
    private val addr = InetAddress.getByName("127.0.0.1")
    private val info = dir.resolve("desktop.endpoint")
    private var channel: FileChannel? = null
    private var server: ServerSocket? = null

    fun start(args: List<String>, receive: (List<String>) -> Unit): Boolean {
        Files.createDirectories(dir)
        val file = FileChannel.open(dir.resolve("desktop.lock"), CREATE, WRITE)
        channel = file
        if (try { file.tryLock() } catch (_: OverlappingFileLockException) { null } == null) {
            file.close()
            val bytes = JSONArray(args).toString().toByteArray()
            require(bytes.size <= 262144)
            repeat(30) {
                val endpoint = runCatching { Files.readAllLines(info) }.getOrNull()
                if (endpoint?.size == 3) {
                    val socket = Socket()
                    socket.use {
                        if (runCatching { socket.connect(InetSocketAddress(addr, endpoint[0].toInt()), 200) }.isSuccess) {
                            socket.soTimeout = 2500
                            val input = DataInputStream(socket.getInputStream())
                            if (input.readUTF() == endpoint[1]) {
                                DataOutputStream(socket.getOutputStream()).apply {
                                    writeUTF(endpoint[2])
                                    writeInt(bytes.size)
                                    write(bytes)
                                    flush()
                                }
                                check(input.readBoolean()) { "主窗口未接收启动参数" }
                                return false
                            }
                        }
                    }
                }
                Thread.sleep(100)
            }
            error("Coda 已在运行，但主窗口暂时无法响应")
        }
        val listener = ServerSocket(0, 8, addr)
        server = listener
        val hello = UUID.randomUUID().toString()
        val token = UUID.randomUUID().toString()
        Files.write(info, listOf(listener.localPort.toString(), hello, token))
        thread(name = "Coda launch listener", isDaemon = true) {
            while (!listener.isClosed) runCatching {
                listener.accept().use { socket ->
                    socket.soTimeout = 2000
                    val output = DataOutputStream(socket.getOutputStream())
                    output.writeUTF(hello)
                    val input = DataInputStream(socket.getInputStream())
                    require(input.readUTF() == token)
                    val count = input.readInt()
                    require(count in 2..262144)
                    val data = ByteArray(count)
                    input.readFully(data)
                    val array = JSONArray(data.decodeToString())
                    receive(List(array.length()) { array.getString(it) })
                    output.writeBoolean(true)
                }
            }
        }
        return true
    }

    override fun close() {
        try {
            server?.close()
            if (server != null) runCatching { Files.deleteIfExists(info) }
            server = null
        } finally { channel?.close() }
    }
}
