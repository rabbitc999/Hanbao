package com.rabbitc.hanbao.core.backup

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * 中转站备份协议的本机回环测试。
 *
 * 不起 Android、不连真机，用 [ServerSocket] 模拟 Rust 服务端，锁住两件事：
 * 1. 上传头发的是 `UPLOAD\t<size>\t<name>`，文件字节原样到达；
 * 2. 下载按 `OK\t<size>\t<name>` 后完整收字节，并落到指定临时文件。
 */
class PcBackupClientTest {

    @Test
    fun `parse backup port from relay discovery response`() {
        assertEquals(
            29333,
            PcBackupClient.parseBackupPort("""{"data":{"ok":true,"enabled":true,"port":29333}}"""),
        )
        assertTrue(PcBackupClient.parseBackupPort("""{"data":{"port":0}}""") == null)
        assertTrue(PcBackupClient.parseBackupPort("""{"data":{"port":70000}}""") == null)
        assertTrue(PcBackupClient.parseBackupPort("""{"data":{}}""") == null)
        assertTrue(PcBackupClient.parseBackupPort("not-json") == null)
    }

    @Test
    fun `host is taken from relay service base url`() {
        assertEquals("192.168.1.5", PcBackupClient.hostOf("http://192.168.1.5:8895/v1"))
        assertEquals("relay.example.com", PcBackupClient.hostOf(" https://relay.example.com/v1 "))
        assertEquals("192.168.1.7", PcBackupClient.hostOf("192.168.1.7:8895"))
        assertEquals("::1", PcBackupClient.hostOf("http://[::1]:8895/v1"))
        assertTrue(PcBackupClient.hostOf("") == null)
        assertTrue(PcBackupClient.hostOf("   ") == null)
        assertTrue(PcBackupClient.hostOf("http://") == null)
    }

    @Test
    fun `upload sends line header and exact bytes`() {
        val source = File.createTempFile("pc-backup-", ".bak")
        source.writeBytes(ByteArray(4096) { (it * 31).toByte() })
        val received = AtomicReference<ByteArray>()
        val header = AtomicReference<String>()
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        // 模拟服务端：先读协议头，再收齐声明字节，最后回 OK。
        val worker = thread(isDaemon = true) {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                val line = readLine(input)
                header.set(line)
                val size = line.split('\t')[1].toLong()
                received.set(readExactly(input, size))
                socket.getOutputStream().apply {
                    write("OK\t${source.name}\n".toByteArray())
                    flush()
                }
            }
        }

        // 客户端发起上传，完成后核对协议头与收到的字节。
        try {
            val result = PcBackupClient.upload("127.0.0.1", server.localPort, source)
            worker.join(5_000)
            assertTrue(result.ok)
            assertEquals(source.name, result.fileName)
            assertTrue(header.get().startsWith("UPLOAD\t${source.length()}\t"))
            assertArrayEquals(source.readBytes(), received.get())
        } finally {
            server.close()
            source.delete()
        }
    }

    @Test
    fun `download reads announced size and writes destination`() {
        val payload = ByteArray(8192) { (it * 17).toByte() }
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val destination = File.createTempFile("pc-load-", ".bak")
        destination.delete()
        // 模拟服务端：收到 DOWNLOAD 指令后回 OK 头并写出完整负载。
        val worker = thread(isDaemon = true) {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                assertEquals("DOWNLOAD", readLine(input))
                socket.getOutputStream().apply {
                    write("OK\t${payload.size}\tremote.bak\n".toByteArray())
                    write(payload)
                    flush()
                }
            }
        }

        // 客户端下载到临时文件，核对文件名与落盘内容。
        try {
            val result = PcBackupClient.download("127.0.0.1", server.localPort, destination)
            worker.join(5_000)
            assertTrue(result.ok)
            assertEquals("remote.bak", result.fileName)
            assertNotNull(result.file)
            assertArrayEquals(payload, destination.readBytes())
        } finally {
            server.close()
            destination.delete()
        }
    }

    @Test
    fun `upload with api key carries key in header`() {
        val source = File.createTempFile("pc-backup-key-", ".bak")
        source.writeBytes(ByteArray(128) { it.toByte() })
        val header = AtomicReference<String>()
        val received = AtomicReference<ByteArray>()
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        // 模拟 Rust 服务端按 KEY 独立存储：UPLOAD\t<KEY>\t<size>\t<name>。
        val worker = thread(isDaemon = true) {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                val line = readLine(input)
                header.set(line)
                val parts = line.split('\t')
                val size = parts[2].toLong()
                received.set(readExactly(input, size))
                socket.getOutputStream().apply {
                    write("OK\t${source.name}\n".toByteArray())
                    flush()
                }
            }
        }
        try {
            val result = PcBackupClient.upload("127.0.0.1", server.localPort, source, " sk-hb-testkey ")
            worker.join(5_000)
            assertTrue(result.ok)
            assertEquals("UPLOAD\tsk-hb-testkey\t${source.length()}\t${source.name}", header.get())
            assertArrayEquals(source.readBytes(), received.get())
        } finally {
            server.close()
            source.delete()
        }
    }

    @Test
    fun `download with api key requests key scoped backup`() {
        val payload = ByteArray(256) { (it * 7).toByte() }
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val destination = File.createTempFile("pc-load-key-", ".bak")
        destination.delete()
        val worker = thread(isDaemon = true) {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                assertEquals("DOWNLOAD\tsk-hb-testkey", readLine(input))
                socket.getOutputStream().apply {
                    write("OK\t${payload.size}\tremote.bak\n".toByteArray())
                    write(payload)
                    flush()
                }
            }
        }
        try {
            val result = PcBackupClient.download("127.0.0.1", server.localPort, destination, "sk-hb-testkey")
            worker.join(5_000)
            assertTrue(result.ok)
            assertNotNull(result.file)
            assertArrayEquals(payload, destination.readBytes())
        } finally {
            server.close()
            destination.delete()
        }
    }

    @Test
    fun `list reads key scoped backup entries`() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val worker = thread(isDaemon = true) {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                assertEquals("LIST\tsk-hb-testkey", readLine(input))
                socket.getOutputStream().apply {
                    write(
                        (
                            "OK\t2\n" +
                                "newer.bak\t4096\t1700000200\n" +
                                "older.bak\t1024\t1700000100\n"
                            ).toByteArray()
                    )
                    flush()
                }
            }
        }
        try {
            val result = PcBackupClient.list("127.0.0.1", server.localPort, "sk-hb-testkey")
            worker.join(5_000)
            assertTrue(result.ok)
            assertEquals(2, result.entries.size)
            assertEquals("newer.bak", result.entries[0].name)
            assertEquals(4096L, result.entries[0].size)
            assertEquals(1700000200L, result.entries[0].modifiedEpochSecs)
            assertEquals("older.bak", result.entries[1].name)
        } finally {
            server.close()
        }
    }

    @Test
    fun `download with file name requests that backup`() {
        val payload = ByteArray(300) { (it * 11).toByte() }
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val destination = File.createTempFile("pc-load-named-", ".bak")
        destination.delete()
        val worker = thread(isDaemon = true) {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                assertEquals("DOWNLOAD\tsk-hb-testkey\told.bak", readLine(input))
                socket.getOutputStream().apply {
                    write("OK\t${payload.size}\told.bak\n".toByteArray())
                    write(payload)
                    flush()
                }
            }
        }
        try {
            val result = PcBackupClient.download(
                "127.0.0.1", server.localPort, destination, "sk-hb-testkey", "old.bak",
            )
            worker.join(5_000)
            assertTrue(result.ok)
            assertEquals("old.bak", result.fileName)
            assertArrayEquals(payload, destination.readBytes())
        } finally {
            server.close()
            destination.delete()
        }
    }

    @Test
    fun `invalid file name is rejected before connecting`() {
        val bad = PcBackupClient.download(
            "127.0.0.1", 1, File("unused.bak"), "sk-hb-testkey", "../old.bak",
        )
        assertFalse(bad.ok)
        assertTrue(bad.message.contains("文件名"))
    }

    @Test
    fun `invalid api key is rejected before connecting`() {
        val source = File.createTempFile("pc-backup-bad-", ".bak")
        source.writeBytes(byteArrayOf(1, 2, 3))
        try {
            val upload = PcBackupClient.upload("127.0.0.1", 1, source, "not-a-key")
            assertFalse(upload.ok)
            assertTrue(upload.message.contains("API KEY"))
            val bad = PcBackupClient.download(
                "127.0.0.1", 1, File(source.path + ".out"), "sk-hb-bad\tkey",
            )
            assertFalse(bad.ok)
            assertTrue(bad.message.contains("API KEY"))
        } finally {
            source.delete()
        }
    }

    /** 从模拟服务端输入流读取一行以换行结尾的协议头，用于断言上传与下载指令。 */
    private fun readLine(input: InputStream): String {
        val bytes = java.io.ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value < 0) error("server closed")
            if (value == '\n'.code) return bytes.toString("UTF-8")
            if (value != '\r'.code) bytes.write(value)
        }
    }

    /**
     * 从输入流精确读取指定长度的字节，模拟服务端收齐上传文件内容。
     *
     * @param input 模拟服务端套接字的输入流
     * @param size 协议头声明的文件字节数
     */
    private fun readExactly(input: InputStream, size: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        var remaining = size
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) error("short read")
            out.write(buffer, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }
}
