package com.wangzan101.mika.core.device.adb

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException
import kotlin.concurrent.thread

class AdbConnectionException(val reason: Reason, message: String, cause: Throwable? = null) : IOException(message, cause) {
    enum class Reason {
        /** 目标不是本机自己的地址:建 Socket 前拒绝,不能按网络故障重试。 */
        NOT_LOCAL,
        CONNECT_FAILED,
        TLS_FAILED,
        /** 设备不认这把钥匙(没配对、被撤销或授权过期),要重新配对。 */
        UNAUTHORIZED,
        PROTOCOL,
    }
}

/**
 * 到 adbd 的一条连接。握手:发 CNXN → 设备回 STLS → 回 STLS 并以已配对的证书做 TLS 1.3 →
 * 设备在 TLS 上发 CNXN(横幅)。之后在其上多路复用流:OPEN → OKAY,WRTE 每包都要等对方 OKAY。
 * 不声明任何 feature(不用 delayed ack),OPEN 的 arg1 因此为 0。
 */
class AdbConnection private constructor(
    private val socket: Socket,
    private val input: DataInputStream,
    private val output: OutputStream,
    /** 设备横幅,如 `device::ro.product.name=…;features=…`。 */
    val banner: String,
    private val peerVersion: Int,
    private val peerMaxData: Int,
    private val timeoutMs: Int,
) : Closeable {
    private val streams = ConcurrentHashMap<Int, AdbStream>()
    private val nextId = AtomicInteger(1)
    @Volatile private var closed = false

    private val reader = thread(isDaemon = true, name = "adb-reader") { readLoop() }

    val isClosed: Boolean get() = closed

    /** 运行 `exec:` 服务:命令的原始标准输出(不经 pty),写入的数据进它的标准输入。 */
    fun exec(command: String): AdbStream = open("exec:$command")

    fun open(destination: String): AdbStream {
        if (closed) throw IOException("adb connection closed")
        val s = AdbStream(nextId.getAndIncrement())
        streams[s.localId] = s
        send(AdbMessage(AdbMessage.OPEN, s.localId, 0, (destination + "\u0000").toByteArray(Charsets.UTF_8)))
        val ok = try {
            s.opened.get(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            streams.remove(s.localId)
            throw IOException("open '$destination' timed out", e)
        }
        if (!ok) {
            streams.remove(s.localId)
            throw IOException("device refused '$destination'")
        }
        return s
    }

    override fun close() {
        closed = true
        runCatching { socket.close() }
        streams.values.forEach { it.remoteClosed() }
        streams.clear()
    }

    private fun send(m: AdbMessage) {
        val bytes = m.encode()
        synchronized(output) {
            output.write(bytes)
            output.flush()
        }
    }

    private fun readLoop() {
        try {
            while (!closed) {
                val m = AdbMessage.read(input, AdbMessage.MAX_PAYLOAD, peerVersion < AdbMessage.VERSION_SKIP_CHECKSUM) ?: break
                val s = streams[m.arg1]
                when (m.command) {
                    AdbMessage.OKAY -> if (s != null) {
                        if (s.remoteId == 0) {
                            s.remoteId = m.arg0
                            s.opened.complete(true)
                        } else {
                            s.acks.release()
                        }
                    }
                    AdbMessage.WRTE -> if (s != null) {
                        // 队列满=消费方停读或对端异常：标记溢出并关流，消费方
                        // read() 抛 IOException（不把截断数据伪装成正常 EOF），
                        // 不阻塞读循环堆积内存。
                        if (!s.incoming.offer(m.data)) {
                            s.markOverflow()
                            streams.remove(s.localId)
                            send(AdbMessage(AdbMessage.CLSE, s.localId, s.remoteId))
                        } else {
                            send(AdbMessage(AdbMessage.OKAY, s.localId, s.remoteId))
                        }
                    }
                    AdbMessage.CLSE -> if (s != null) {
                        streams.remove(s.localId)
                        s.opened.complete(false)
                        s.remoteClosed()
                    }
                    else -> Unit // 连接建立后的 CNXN/AUTH 等不处理
                }
            }
        } catch (_: IOException) {
        } finally {
            close()
        }
    }

    /** 一条流。[read] 阻塞到有数据,流结束返回 null。 */
    inner class AdbStream internal constructor(val localId: Int) : Closeable {
        @Volatile internal var remoteId = 0
        internal val opened = CompletableFuture<Boolean>()
        internal val acks = Semaphore(0)
        // 复审修复：队列有界。adbd 异常狂发 WRTE 而消费方停读时，无界队列
        // 会把守护进程内存吃光；满时读循环标记溢出关流，read() 抛
        // IOException，不静默堆积、也不把截断数据伪装成正常 EOF。
        internal val incoming = LinkedBlockingQueue<ByteArray>(INCOMING_CAPACITY)
        @Volatile private var remoteGone = false
        @Volatile private var localClosed = false
        // 溢出标志：置位后 read() 在排空到 EOF 处抛 IOException，
        // readAll() 因此不会把截断数据当完整结果返回。
        @Volatile private var overflowed = false

        fun read(): ByteArray? {
            // 复审修复：读带超时。分片 poll 检查流/连接关闭，空闲超过
            // READ_IDLE_TIMEOUT_MS 抛 IOException，不再永久阻塞在 take()。
            val deadline = System.currentTimeMillis() + READ_IDLE_TIMEOUT_MS
            while (true) {
                val b = incoming.poll(READ_POLL_MS, TimeUnit.MILLISECONDS)
                if (b != null) {
                    if (b === EOF) {
                        incoming.offer(EOF)
                        if (overflowed) throw IOException("adb stream incoming overflow (queue full, data truncated)")
                        return null
                    }
                    return b
                }
                if (remoteGone || localClosed || closed) {
                    if (overflowed) throw IOException("adb stream incoming overflow (queue full, data truncated)")
                    return null
                }
                if (System.currentTimeMillis() > deadline) {
                    throw IOException("adb stream read idle timeout (${READ_IDLE_TIMEOUT_MS}ms)")
                }
            }
        }

        /** 读到对方关闭为止。累积总量超 [READ_ALL_MAX_BYTES] 抛 IOException，
         *  不拿无界缓冲换 OOM（短命令输出远小于此上限）。 */
        fun readAll(): ByteArray {
            val out = ByteArrayOutputStream()
            while (true) {
                val b = read() ?: return out.toByteArray()
                if (out.size() + b.size > READ_ALL_MAX_BYTES) {
                    throw IOException("adb stream readAll exceeds cap ($READ_ALL_MAX_BYTES bytes)")
                }
                out.write(b)
            }
        }

        fun readText(): String = readAll().toString(Charsets.UTF_8)

        fun write(data: ByteArray) {
            var pos = 0
            while (pos < data.size) {
                if (remoteGone || localClosed) throw IOException("stream closed")
                val n = minOf(peerMaxData, data.size - pos)
                send(AdbMessage(AdbMessage.WRTE, localId, remoteId, data.copyOfRange(pos, pos + n)))
                if (!acks.tryAcquire(timeoutMs.toLong(), TimeUnit.MILLISECONDS)) throw IOException("write not acknowledged")
                if (remoteGone) throw IOException("stream closed")
                pos += n
            }
        }

        val inputStream: InputStream get() = object : InputStream() {
            private var buf = ByteArray(0)
            private var off = 0
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
            }
            override fun read(b: ByteArray, o: Int, len: Int): Int {
                if (len == 0) return 0
                while (off >= buf.size) {
                    buf = this@AdbStream.read() ?: return -1
                    off = 0
                }
                val n = minOf(len, buf.size - off)
                System.arraycopy(buf, off, b, o, n)
                off += n
                return n
            }
        }

        internal fun remoteClosed() {
            remoteGone = true
            opened.complete(false)
            acks.release()
            // 正常关闭：不清空积压，消费方先读完已入队数据再见 EOF；
            // 队列满放不进 EOF 说明数据已积压到溢出量级，按溢出处理
            // （清队列放 EOF，read() 抛错，不伪装完整结果）。
            if (!incoming.offer(EOF)) {
                overflowed = true
                incoming.clear()
                incoming.offer(EOF)
            }
        }

        /** 入站队列溢出：数据已被丢弃，标记后 read() 抛 IOException。 */
        internal fun markOverflow() {
            overflowed = true
            remoteGone = true
            opened.complete(false)
            acks.release()
            incoming.clear()
            incoming.offer(EOF)
        }

        override fun close() {
            if (localClosed) return
            localClosed = true
            if (!remoteGone && !closed) runCatching { send(AdbMessage(AdbMessage.CLSE, localId, remoteId)) }
            streams.remove(localId)
            remoteClosed()
        }
    }

    companion object {
        private val EOF = ByteArray(0)
        // 复审修复常数：入站队列 128 包（每包 ≤256KB，上限约 32MB）；
        // 读空闲上限 120s（守护进程命令均为短命令，120s 无数据视为半死连接）；
        // poll 分片 1s 检查关闭标志。soTimeout 与读空闲上限同值。
        // readAll 累积上限 32MB：短命令输出（dumpsys 级别）远小于此，
        // 超限视为对端输出失控，抛错不 OOM。
        private const val INCOMING_CAPACITY = 128
        private const val READ_IDLE_TIMEOUT_MS = 120_000L
        private const val READ_POLL_MS = 1_000L
        private const val READ_ALL_MAX_BYTES = 32 * 1024 * 1024
        private val HOST_BANNER = "host::\u0000".toByteArray(Charsets.US_ASCII)

        /**
         * 连上本机 [host]:[port] 的 adbd。校验结果同时就是实际连接地址,不再解析原 host。
         * 无线调试端口走 TLS;`adb tcpip` 打开的端口走老式 RSA 认证(见 [legacyAuth]),钥匙用 [tls] 里同一把。
         * [offerKey] 为真时,钥匙还没被信任就把公钥交给设备,手机弹「允许 USB 调试吗」,最多等 [authWaitMs]。
         */
        fun open(
            host: String,
            port: Int,
            tls: AdbTls,
            timeoutMs: Int = 10_000,
            offerKey: Boolean = false,
            authWaitMs: Int = 60_000,
        ): AdbConnection {
            val target = AdbHosts.ownSocketAddress(host, port) ?: throw AdbConnectionException(
                AdbConnectionException.Reason.NOT_LOCAL,
                "refusing to connect to $host: adb is only reachable on this device",
            )
            val plain = Socket()
            try {
                plain.tcpNoDelay = true
                plain.connect(target, timeoutMs)
                plain.soTimeout = timeoutMs
            } catch (e: IOException) {
                plain.close()
                throw AdbConnectionException(AdbConnectionException.Reason.CONNECT_FAILED, "cannot connect to $host:$port", e)
            }
            try {
                return handshake(plain, target, tls, timeoutMs, offerKey, authWaitMs)
            } catch (e: Throwable) {
                runCatching { plain.close() }
                throw e
            }
        }

        private fun handshake(
            plain: Socket, target: InetSocketAddress, tls: AdbTls, timeoutMs: Int, offerKey: Boolean, authWaitMs: Int,
        ): AdbConnection {
            val out = plain.getOutputStream()
            out.write(AdbMessage(AdbMessage.CNXN, AdbMessage.VERSION, AdbMessage.MAX_PAYLOAD, HOST_BANNER).encode())
            out.flush()
            val first = AdbMessage.read(DataInputStream(plain.getInputStream()))
                ?: throw AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "device closed the connection")
            return when (first.command) {
                AdbMessage.CNXN -> finish(plain, DataInputStream(plain.getInputStream()), out, first, timeoutMs)
                AdbMessage.STLS -> {
                    out.write(AdbMessage(AdbMessage.STLS, AdbMessage.STLS_VERSION, 0).encode())
                    out.flush()
                    val ssl = try {
                        tls.wrap(plain, target, client = true)
                    } catch (e: IOException) {
                        throw AdbConnectionException(AdbConnectionException.Reason.TLS_FAILED, "TLS handshake failed", e)
                    }
                    val input = DataInputStream(ssl.inputStream)
                    // TLS 1.3 里设备拒绝客户端证书发生在握手之后,表现为读第一个包时出错或断开。
                    // 客户端分不清是 adbd 不认这把钥匙,还是另一个服务接住了这次握手,由调用方再试(见 AdbConnectPort)
                    val cnxn = try {
                        AdbMessage.read(input)
                    } catch (e: SSLException) {
                        throw AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "TLS rejected our certificate (key not paired, or another service took the handshake)", e)
                    } catch (e: IOException) {
                        if (e is java.net.SocketTimeoutException) throw AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "no CNXN from device", e)
                        null
                    } ?: throw AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "device closed the connection after TLS (key not paired?)")
                    if (cnxn.command != AdbMessage.CNXN) throw AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "expected CNXN, got $cnxn")
                    finish(ssl, input, ssl.outputStream, cnxn, timeoutMs)
                }
                AdbMessage.AUTH -> legacyAuth(plain, out, first, tls.identity, timeoutMs, offerKey, authWaitMs)
                else -> throw AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "unexpected $first")
            }
        }

        /**
         * 老式认证(`adb tcpip` 的端口):设备发 TOKEN,我们回签名;不认就再发一次 TOKEN,这时 [offerKey] 才交公钥、等用户点允许。
         * 用户点了「始终允许」后这把钥匙记进系统,以后签名直接通过。
         */
        private fun legacyAuth(
            plain: Socket, out: OutputStream, first: AdbMessage, identity: AdbIdentity, timeoutMs: Int, offerKey: Boolean, authWaitMs: Int,
        ): AdbConnection {
            val input = DataInputStream(plain.getInputStream())
            var msg = first
            var signed = false
            while (true) {
                when {
                    msg.command == AdbMessage.CNXN -> return finish(plain, input, out, msg, timeoutMs)
                    msg.command == AdbMessage.AUTH && msg.arg0 == AdbMessage.AUTH_TOKEN && !signed -> {
                        out.write(AdbMessage(AdbMessage.AUTH, AdbMessage.AUTH_SIGNATURE, 0, LegacyAuth.sign(identity, msg.data)).encode())
                        out.flush()
                        signed = true
                    }
                    msg.command == AdbMessage.AUTH && msg.arg0 == AdbMessage.AUTH_TOKEN -> {
                        if (!offerKey) throw AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "key not authorized on the adb tcp port")
                        val key = (identity.adbPublicKey + "\u0000").toByteArray(Charsets.US_ASCII)
                        out.write(AdbMessage(AdbMessage.AUTH, AdbMessage.AUTH_RSAPUBLICKEY, 0, key).encode())
                        out.flush()
                        plain.soTimeout = authWaitMs
                    }
                    else -> throw AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "unexpected $msg during legacy auth")
                }
                msg = try {
                    AdbMessage.read(input)
                } catch (e: java.net.SocketTimeoutException) {
                    throw AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "nobody allowed the key in time", e)
                } catch (e: IOException) {
                    null
                } ?: throw AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "device closed the connection during legacy auth")
            }
        }

        private fun finish(socket: Socket, input: DataInputStream, out: OutputStream, cnxn: AdbMessage, timeoutMs: Int): AdbConnection {
            // 复审修复：soTimeout 非 0。连接空闲超时后读循环退出关连接，
            // 不让半死连接永久挂住守护进程。取与读空闲上限协调的保守值。
            socket.soTimeout = READ_IDLE_TIMEOUT_MS.toInt()
            val banner = cnxn.data.toString(Charsets.UTF_8).trimEnd('\u0000')
            val maxData = if (cnxn.arg1 in 1..AdbMessage.MAX_PAYLOAD) cnxn.arg1 else 4096
            return AdbConnection(socket, input, out, banner, cnxn.arg0, maxData, timeoutMs)
        }
    }
}
