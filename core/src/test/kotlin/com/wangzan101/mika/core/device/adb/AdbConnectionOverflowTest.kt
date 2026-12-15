package com.wangzan101.mika.core.device.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * AdbConnection 入站有界队列的回归测试（复审修复）：假 adbd 经明文 CNXN
 * 路径建连，验证队列溢出抛错（不伪装正常 EOF）、readAll 累积上限、
 * 正常 CLSE 时已入队数据不丢。
 */
class AdbConnectionOverflowTest {

    /** 最小假 adbd：CNXN 握手后按场景脚本发 WRTE/CLSE。 */
    private class FakeAdbd(private val script: (Socket, DataInputStream, Int) -> Unit) {
        val server = ServerSocket(0)
        val port: Int get() = server.localPort
        @Volatile var failure: Throwable? = null

        fun start() {
            thread(isDaemon = true, name = "fake-adbd") {
                try {
                    val s = server.accept()
                    val input = DataInputStream(s.getInputStream())
                    val out = s.getOutputStream()
                    val cnxn = AdbMessage.read(input) ?: error("no CNXN")
                    check(cnxn.command == AdbMessage.CNXN)
                    out.write(AdbMessage(AdbMessage.CNXN, AdbMessage.VERSION, AdbMessage.MAX_PAYLOAD, "device::test\u0000".toByteArray()).encode())
                    out.flush()
                    // 等 OPEN，回 OKAY(remoteId=7)
                    val open = AdbMessage.read(input) ?: error("no OPEN")
                    check(open.command == AdbMessage.OPEN)
                    val localId = open.arg0
                    out.write(AdbMessage(AdbMessage.OKAY, 7, localId).encode())
                    out.flush()
                    script(s, input, localId)
                } catch (t: Throwable) {
                    failure = t
                }
            }
        }

        fun close() = runCatching { server.close() }
    }

    private fun connect(port: Int): AdbConnection {
        val tls = AdbTls(
            AdbIdentity.generate("overflow-test"),
            exporter = KeyingMaterialExporter { _, _, _ -> throw UnsupportedOperationException("plain path only") },
        )
        return AdbConnection.open("127.0.0.1", port, tls, timeoutMs = 5_000)
    }

    private fun wrte(out: java.io.OutputStream, localId: Int, data: ByteArray) {
        out.write(AdbMessage(AdbMessage.WRTE, 7, localId, data).encode())
        out.flush()
    }

    @Test
    fun normalClosePreservesQueuedData() {
        val fake = FakeAdbd { s, _, localId ->
            val out = s.getOutputStream()
            wrte(out, localId, "abc".toByteArray())
            wrte(out, localId, "def".toByteArray())
            wrte(out, localId, "ghi".toByteArray())
            out.write(AdbMessage(AdbMessage.CLSE, 7, localId).encode())
            out.flush()
        }
        fake.start()
        val conn = connect(fake.port)
        val stream = conn.exec("test")
        assertEquals("abcdefghi", stream.readText())
        conn.close()
        fake.close()
    }

    @Test
    fun queueOverflowThrowsInsteadOfFakeEof() {
        val fake = FakeAdbd { s, _, localId ->
            val out = s.getOutputStream()
            val chunk = ByteArray(1024) { 0x61 }
            // 不等 OKAY 狂发，消费方停读时入站队列(128 包)必溢出
            repeat(400) { wrte(out, localId, chunk) }
        }
        fake.start()
        val conn = connect(fake.port)
        val stream = conn.exec("flood")
        Thread.sleep(800) // 让读循环把队列灌满并触发溢出
        val e = assertThrows(IOException::class.java) { stream.readAll() }
        assertTrue("expected overflow, got: ${e.message}", e.message!!.contains("overflow"))
        conn.close()
        fake.close()
    }

    @Test
    fun readAllCapThrows() {
        val fake = FakeAdbd { s, input, localId ->
            val out = s.getOutputStream()
            val chunk = ByteArray(256 * 1024) { 0x62 }
            // 按流控逐包等 OKAY，队列不溢出，累积量冲过 readAll 上限(32MB)
            repeat(140) {
                wrte(out, localId, chunk)
                // 读掉客户端回的 OKAY（或 CLSE）
                val m = AdbMessage.read(input) ?: return@FakeAdbd
                if (m.command == AdbMessage.CLSE) return@FakeAdbd
            }
            out.write(AdbMessage(AdbMessage.CLSE, 7, localId).encode())
            out.flush()
        }
        fake.start()
        val conn = connect(fake.port)
        val stream = conn.exec("big")
        val e = assertThrows(IOException::class.java) { stream.readAll() }
        assertTrue("expected cap, got: ${e.message}", e.message!!.contains("cap"))
        conn.close()
        fake.close()
    }
}
