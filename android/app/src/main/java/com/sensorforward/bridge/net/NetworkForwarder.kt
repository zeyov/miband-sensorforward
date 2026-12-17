package com.sensorforward.bridge.net

import com.sensorforward.bridge.data.CsvRecorder
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Forwards the same CSV lines that are written to the session file over TCP or UDP.
 * A single worker thread owns all socket I/O; sendChunk() only enqueues (never blocks the UI).
 * The stream starts with CsvRecorder.STREAM_HEADER, then one chunk per accelerometer frame.
 * TCP reconnects automatically every ~1.5s; UDP resolves the host each retry cycle.
 */
class NetworkForwarder {

    enum class Transport { OFF, TCP, UDP }

    data class Config(
        val transport: Transport = Transport.UDP,
        val host: String = "192.168.1.100",
        val port: Int = 9000
    )

    data class Stats(
        val enabled: Boolean = false,
        val config: Config = Config(),
        val state: String = "OFF",
        val chunks: Long = 0,
        val bytes: Long = 0,
        val errors: Long = 0,
        val dropped: Long = 0,
        val lastError: String = ""
    )

    private val queue = LinkedBlockingQueue<String>(256)
    private val chunks = AtomicLong(0)
    private val bytes = AtomicLong(0)
    private val errors = AtomicLong(0)
    private val dropped = AtomicLong(0)

    @Volatile private var running = false
    @Volatile private var cfg = Config()
    @Volatile private var state = "OFF"
    @Volatile private var lastError = ""
    @Volatile private var worker: Thread? = null

    fun currentConfig(): Config = cfg

    fun start(config: Config): Boolean {
        if (config.transport == Transport.OFF) return false
        val host = config.host.trim()
        if (host.isEmpty() || config.port !in 1..65535) return false
        stop()
        cfg = config.copy(host = host)
        chunks.set(0)
        bytes.set(0)
        errors.set(0)
        dropped.set(0)
        lastError = ""
        queue.clear()
        queue.offer(CsvRecorder.STREAM_HEADER)
        running = true
        state = "CONNECTING"
        val t = Thread({ runLoop(cfg) }, "sensor-forward-network")
        t.isDaemon = true
        t.start()
        worker = t
        return true
    }

    fun stop() {
        if (!running && worker == null) {
            state = "OFF"
            return
        }
        running = false
        val t = worker
        worker = null
        queue.offer(POISON)
        t?.interrupt()
        try {
            t?.join(600)
        } catch (_: InterruptedException) {
        }
        queue.clear()
        state = "OFF"
    }

    fun sendChunk(chunk: String) {
        if (!running || chunk.isEmpty()) return
        if (!queue.offer(chunk)) {
            dropped.incrementAndGet()
        }
    }

    fun stats(): Stats = Stats(
        enabled = running,
        config = cfg,
        state = if (running) state else "OFF",
        chunks = chunks.get(),
        bytes = bytes.get(),
        errors = errors.get(),
        dropped = dropped.get(),
        lastError = lastError
    )

    private fun runLoop(config: Config) {
        var socket: Socket? = null
        var writer: BufferedWriter? = null
        var udp: DatagramSocket? = null
        var udpTarget: InetSocketAddress? = null
        var lastConnectAttempt = 0L

        fun closeTcp() {
            try {
                writer?.close()
            } catch (_: Exception) {
            }
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            writer = null
            socket = null
        }

        fun closeUdp() {
            try {
                udp?.close()
            } catch (_: Exception) {
            }
            udp = null
            udpTarget = null
        }

        try {
            while (running) {
                val now = System.currentTimeMillis()
                if (config.transport == Transport.TCP && writer == null && now - lastConnectAttempt >= 1500L) {
                    lastConnectAttempt = now
                    state = "CONNECTING"
                    try {
                        val s = Socket()
                        s.tcpNoDelay = true
                        s.connect(InetSocketAddress(config.host, config.port), 4000)
                        socket = s
                        writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8), 8192)
                        state = "CONNECTED"
                    } catch (e: Exception) {
                        closeTcp()
                        state = "RETRYING"
                        lastError = describeConnectError(e)
                        errors.incrementAndGet()
                    }
                }
                if (config.transport == Transport.UDP && (udp == null || udpTarget == null) && now - lastConnectAttempt >= 1500L) {
                    lastConnectAttempt = now
                    state = "CONNECTING"
                    try {
                        val addr = InetAddress.getByName(config.host)
                        if (udp == null) udp = DatagramSocket()
                        udpTarget = InetSocketAddress(addr, config.port)
                        state = "CONNECTED"
                    } catch (e: Exception) {
                        closeUdp()
                        state = "RETRYING"
                        lastError = describe(e)
                        errors.incrementAndGet()
                    }
                }

                val chunk: String? = try {
                    queue.poll(150L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    if (!running) break
                    continue
                }
                if (chunk == null) {
                    val wIdle = writer
                    if (config.transport == Transport.TCP && wIdle != null) {
                        try {
                            wIdle.flush()
                        } catch (e: Exception) {
                            lastError = describe(e)
                            errors.incrementAndGet()
                            closeTcp()
                            state = "RETRYING"
                        }
                    }
                    continue
                }
                if (chunk === POISON) break

                if (config.transport == Transport.TCP) {
                    val w = writer
                    if (w == null) {
                        dropped.incrementAndGet()
                        continue
                    }
                    try {
                        w.write(chunk)
                        w.flush()
                        chunks.incrementAndGet()
                        bytes.addAndGet(chunk.toByteArray(StandardCharsets.UTF_8).size.toLong())
                    } catch (e: Exception) {
                        lastError = describe(e)
                        errors.incrementAndGet()
                        dropped.incrementAndGet()
                        closeTcp()
                        state = "RETRYING"
                    }
                } else {
                    val sock = udp
                    val target = udpTarget
                    if (sock == null || target == null) {
                        dropped.incrementAndGet()
                        continue
                    }
                    try {
                        val data = chunk.toByteArray(StandardCharsets.UTF_8)
                        var offset = 0
                        while (offset < data.size) {
                            val len = minOf(60_000, data.size - offset)
                            sock.send(DatagramPacket(data, offset, len, target))
                            offset += len
                        }
                        chunks.incrementAndGet()
                        bytes.addAndGet(data.size.toLong())
                    } catch (e: Exception) {
                        lastError = describe(e)
                        errors.incrementAndGet()
                        dropped.incrementAndGet()
                        closeUdp()
                        state = "RETRYING"
                    }
                }
            }
        } finally {
            closeTcp()
            closeUdp()
            if (!running) state = "OFF"
        }
    }

    private fun describe(e: Exception): String = e.javaClass.simpleName + ": " + (e.message ?: "error")

    /** Actionable hints for TCP connect failures (the most common LAN issue is a blocked firewall port). */
    private fun describeConnectError(e: Exception): String {
        return when (e.javaClass.simpleName) {
            "SocketTimeoutException" ->
                "连接超时：电脑防火墙可能拦截了该端口（需在专用网络放行），或手机与电脑不在同一 Wi-Fi/开启了 AP 隔离"
            "ConnectException" ->
                "连接被拒绝：电脑上位机可能未点「开始监听」，或端口不一致"
            "NoRouteToHostException" ->
                "无法到达主机：请确认填的是电脑 WLAN 的局域网 IP（不是 VPN/虚拟网卡 IP）"
            "UnknownHostException" ->
                "无法解析主机地址，请检查 IP 是否填写正确"
            else -> describe(e)
        }
    }

    companion object {
        private const val POISON = "\u0000__STOP__"
    }
}
