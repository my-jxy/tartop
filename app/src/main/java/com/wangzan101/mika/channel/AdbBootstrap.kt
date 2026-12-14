package com.wangzan101.mika.channel

import android.content.Context
import android.os.Build
import android.util.Log
import android.sun.security.x509.AlgorithmId
import android.sun.security.x509.CertificateAlgorithmId
import android.sun.security.x509.CertificateIssuerName
import android.sun.security.x509.CertificateSerialNumber
import android.sun.security.x509.CertificateSubjectName
import android.sun.security.x509.CertificateValidity
import android.sun.security.x509.CertificateVersion
import android.sun.security.x509.CertificateX509Key
import android.sun.security.x509.X500Name
import android.sun.security.x509.X509CertImpl
import android.sun.security.x509.X509CertInfo
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import io.github.muntashirakon.adb.android.AdbMdns
import org.conscrypt.Conscrypt
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 阶段 2 shell 身份自举的 ADB 客户端层（libadb-android 3.1.1，Apache-2.0 授权选用）：
 * App 内经无线调试与本机 adbd 配对（SPAKE2+TLS）、连接（TLS+RSA），以 shell 身份
 * 执行命令拉起守护进程。全程不需要电脑 adb。
 *
 * 密钥对持久化在 filesDir/channel/（adb_private.key / adb_cert.der），只生成一次；
 * 配对后 adbd 侧记住公钥，后续连接免配对码（端口变化靠 mDNS 重新发现）。
 */
object AdbBootstrap {
    private const val LTAG = "MikaBootstrap"
    private const val DEVICE_NAME = "tartop"

    @Volatile private var manager: Manager? = null

    @Volatile var lastPairResult: String = "never"
    @Volatile var lastConnectResult: String = "never"
    @Volatile var lastShellResult: String = "never"

    private class Manager(ctx: Context) : AbsAdbConnectionManager() {
        private val privKey: PrivateKey
        private val cert: Certificate

        init {
            try {
                Security.insertProviderAt(Conscrypt.newProvider(), 1)
            } catch (t: Throwable) {
                Log.w(LTAG, "conscrypt provider insert failed: ${t.message}")
            }
            setApi(Build.VERSION.SDK_INT)
            val dir = File(ctx.filesDir, "channel").apply { mkdirs() }
            val keyFile = File(dir, "adb_private.key")
            val certFile = File(dir, "adb_cert.der")
            if (keyFile.exists() && certFile.exists()) {
                val kf = KeyFactory.getInstance("RSA")
                privKey = kf.generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                cert = CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(certFile.readBytes()))
                Log.i(LTAG, "adb keypair loaded")
            } else {
                val kpg = KeyPairGenerator.getInstance("RSA")
                kpg.initialize(2048, SecureRandom()) // 平台默认强随机源，不钉死 SHA1PRNG
                val kp = kpg.generateKeyPair()
                privKey = kp.private
                val subject = "CN=tartop"
                val alg = "SHA512withRSA"
                val info = X509CertInfo()
                info.set(X509CertInfo.VERSION, CertificateVersion(2))
                info.set(
                    X509CertInfo.SERIAL_NUMBER,
                    CertificateSerialNumber(Random().nextInt() and Int.MAX_VALUE)
                )
                info.set(X509CertInfo.ALGORITHM_ID, CertificateAlgorithmId(AlgorithmId.get(alg)))
                info.set(X509CertInfo.SUBJECT, CertificateSubjectName(X500Name(subject)))
                info.set(X509CertInfo.KEY, CertificateX509Key(kp.public))
                val now = System.currentTimeMillis()
                info.set(
                    X509CertInfo.VALIDITY,
                    CertificateValidity(Date(now - 86400000), Date(now + 86400000L * 3650))
                )
                info.set(X509CertInfo.ISSUER, CertificateIssuerName(X500Name(subject)))
                val impl = X509CertImpl(info)
                impl.sign(privKey, alg)
                cert = impl
                keyFile.writeBytes(privKey.encoded)
                certFile.writeBytes(cert.encoded)
                Log.i(LTAG, "adb keypair generated")
            }
        }

        override fun getPrivateKey(): PrivateKey = privKey
        override fun getCertificate(): Certificate = cert
        override fun getDeviceName(): String = DEVICE_NAME
    }

    @Synchronized
    private fun mgr(ctx: Context): Manager {
        var m = manager
        if (m == null) {
            m = Manager(ctx.applicationContext)
            manager = m
        }
        return m
    }

    fun isConnected(ctx: Context): Boolean = try {
        mgr(ctx).isConnected
    } catch (t: Throwable) {
        false
    }

    /** mDNS 发现无线调试配对服务（_adb-tls-pairing._tcp），返回 host/port，超时返回 null。 */
    fun discoverPairing(ctx: Context, timeoutSec: Long = 15): Pair<String, Int>? {
        val latch = CountDownLatch(1)
        val hostRef = AtomicReference<String?>(null)
        val portRef = AtomicInteger(-1)
        val mdns = AdbMdns(ctx, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { host, port ->
            if (hostRef.compareAndSet(null, host?.hostAddress)) {
                portRef.set(port)
                latch.countDown()
            }
        }
        mdns.start()
        val ok = latch.await(timeoutSec, TimeUnit.SECONDS)
        mdns.stop()
        if (!ok) return null
        val h = hostRef.get() ?: return null
        val p = portRef.get()
        if (p <= 0) return null
        return h to p
    }

    /** 与本机 adbd 配对。host/port 为空时先 mDNS 发现。成功返回 true。 */
    fun pair(ctx: Context, pairingCode: String, host: String? = null, port: Int = -1): Boolean {
        return try {
            val hp = if (host != null && port > 0) host to port else discoverPairing(ctx)
            if (hp == null) {
                lastPairResult = "discover-failed"
                Log.w(LTAG, "pairing service not discovered")
                return false
            }
            Log.i(LTAG, "pairing to ${hp.first}:${hp.second}")
            val ok = mgr(ctx).pair(hp.first, hp.second, pairingCode)
            lastPairResult = if (ok) "ok ${hp.first}:${hp.second}" else "rejected"
            Log.i(LTAG, "pair result=$ok")
            ok
        } catch (t: Throwable) {
            lastPairResult = "error:${t.javaClass.simpleName}:${t.message}"
            Log.e(LTAG, "pair failed", t)
            false
        }
    }

    /** mDNS 发现无线调试连接服务（_adb-tls-connect._tcp），返回 host/port，超时返回 null。 */
    fun discoverConnect(ctx: Context, timeoutSec: Long = 20): Pair<String, Int>? {
        val latch = CountDownLatch(1)
        val hostRef = AtomicReference<String?>(null)
        val portRef = AtomicInteger(-1)
        val mdns = AdbMdns(ctx, AdbMdns.SERVICE_TYPE_TLS_CONNECT) { host, port ->
            if (hostRef.compareAndSet(null, host?.hostAddress)) {
                portRef.set(port)
                latch.countDown()
            }
        }
        mdns.start()
        val ok = latch.await(timeoutSec, TimeUnit.SECONDS)
        mdns.stop()
        if (!ok) return null
        val h = hostRef.get() ?: return null
        val p = portRef.get()
        if (p <= 0) return null
        return h to p
    }

    /**
     * 连接本机 adbd：先 mDNS 发现连接端口直连（发现到的 host 可能是 Wi-Fi 地址，
     * 本机自连时优先试 127.0.0.1 同端口，避开模拟器/路由器对自连 Wi-Fi 地址的怪癖），
     * 发现失败再退回库内 connectTls 自动发现。成功返回 true。
     */
    fun connect(ctx: Context, timeoutSec: Long = 20): Boolean {
        return try {
            val m = mgr(ctx)
            if (m.isConnected) {
                lastConnectResult = "already"
                return true
            }
            val hp = discoverConnect(ctx, timeoutSec)
            if (hp != null) {
                Log.i(LTAG, "connect service discovered ${hp.first}:${hp.second}")
                for (host in listOf("127.0.0.1", hp.first)) {
                    try {
                        if (m.connect(host, hp.second)) {
                            lastConnectResult = "ok $host:${hp.second}"
                            Log.i(LTAG, "connect ok $host:${hp.second}")
                            return true
                        }
                    } catch (t: Throwable) {
                        Log.w(LTAG, "connect $host:${hp.second} failed: ${t.message}")
                        try { m.disconnect() } catch (_: Throwable) {}
                    }
                }
            }
            val ok = m.connectTls(ctx, timeoutSec)
            lastConnectResult = if (ok) "ok-tls" else "failed"
            Log.i(LTAG, "connectTls result=$ok")
            ok
        } catch (t: Throwable) {
            lastConnectResult = "error:${t.javaClass.simpleName}:${t.message}"
            Log.e(LTAG, "connect failed", t)
            false
        }
    }

    fun disconnect(ctx: Context) {
        try {
            mgr(ctx).disconnect()
        } catch (t: Throwable) {
            Log.w(LTAG, "disconnect: ${t.message}")
        }
    }

    /** 以 shell 身份执行一条命令，收集 stdout（超时截断）。未连接时先自动连接一次。 */
    fun shell(ctx: Context, command: String, timeoutSec: Long = 20): String? {
        if (!connect(ctx)) return null
        var stream: AdbStream? = null
        return try {
            stream = mgr(ctx).openStream("shell:$command")
            val input = stream.openInputStream()
            val sb = StringBuilder()
            // 读线程 + 超时：后台子进程可能让 shell 流不关，阻塞 read 会无视 deadline
            val reader = Thread {
                val buf = ByteArray(4096)
                try {
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n > 0) synchronized(sb) { sb.append(String(buf, 0, n, Charsets.UTF_8)) }
                    }
                } catch (_: Throwable) {
                }
            }.apply { isDaemon = true; start() }
            reader.join(timeoutSec * 1000)
            val out = synchronized(sb) { sb.toString() }
            lastShellResult = "ok len=${out.length}"
            out
        } catch (t: Throwable) {
            lastShellResult = "error:${t.javaClass.simpleName}:${t.message}"
            Log.e(LTAG, "shell failed: $command", t)
            null
        } finally {
            try {
                stream?.close()
            } catch (_: Throwable) {
            }
        }
    }
}
