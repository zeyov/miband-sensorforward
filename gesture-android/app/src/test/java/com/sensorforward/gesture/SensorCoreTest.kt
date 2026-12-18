package com.sensorforward.gesture

import com.sensorforward.gesture.sensor.CsvRecorder
import com.sensorforward.gesture.sensor.Protocol
import com.sensorforward.gesture.sensor.SignalProcessor
import com.sensorforward.gesture.sensor.NetworkForwarder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SensorCoreTest {

    @Test
    fun protocolParsesNewFrameWithTiming() {
        val raw = """{"t":"a","s":7,"ts":1700000000000,"dt":20,"u":1000,"d":[[1000,-500,250],[999,-501,249]],"tt":[0,21]}"""
        val msg = Protocol.parse(raw.toByteArray(StandardCharsets.UTF_8))
        assertNotNull(msg)
        assertEquals(Protocol.TYPE_ACCEL, msg!!.type)
        assertEquals(7L, msg.seq)
        assertEquals(20, msg.samplePeriodMs)
        assertEquals(2, msg.samples.size)
        assertEquals(1.0, msg.samples[0][0], 1e-9)
        assertEquals(-0.5, msg.samples[0][1], 1e-9)
        assertEquals(0.25, msg.samples[0][2], 1e-9)
        assertEquals(2, msg.sampleOffsets!!.size)
        assertEquals(1700000000000L, msg.ts)
        assertEquals(21L, msg.sampleOffsets!![1])
    }

    @Test
    fun protocolParsesLegacyFrameWithoutDtOrOffsets() {
        val raw = """{"t":"a","s":3,"ts":1700000000000,"u":1000,"d":[[1000,0,0],[0,1000,0]]}"""
        val msg = Protocol.parse(raw.toByteArray(StandardCharsets.UTF_8))!!
        assertEquals(0, msg.samplePeriodMs)
        assertNull(msg.sampleOffsets)
        assertEquals(2, msg.samples.size)
        assertEquals(1.0, msg.samples[1][1], 1e-9)
    }

    @Test
    fun protocolParsesWrappedHelloWithDeviceInfo() {
        val inner = """{"t":"hello","v":1,"ts":123,"interval":60,"dev":{"brand":"Xiaomi","model":"M2345B1","osVersion":"HyperOS","platformVersion":"1.2.0","deviceType":"watch"}}"""
        val raw = """{"data":${org.json.JSONObject.quote(inner)}}"""
        val msg = Protocol.parse(raw.toByteArray(StandardCharsets.UTF_8))!!
        assertEquals(Protocol.TYPE_HELLO, msg.type)
        assertEquals(60, msg.intervalMs)
        assertEquals("Xiaomi", msg.device.brand)
        assertEquals("M2345B1", msg.device.model)
        assertTrue(msg.device.summary().contains("M2345B1"))
    }

    @Test
    fun protocolParsesEventIntervalAndIgnoresDbgSilently() {
        val evt = Protocol.parse("""{"t":"evt","v":1,"ts":1,"e":"rate","interval":20}""".toByteArray())!!
        assertEquals("rate", evt.event)
        assertEquals(20, evt.intervalMs)
        val dbg = Protocol.parse("""{"t":"dbg","v":1,"ts":1,"sent":3}""".toByteArray())!!
        assertEquals(Protocol.TYPE_DBG, dbg.type)
        val cmd = String(Protocol.command("rate", 20), StandardCharsets.UTF_8)
        assertTrue(cmd.contains("\"c\":\"rate\""))
        assertTrue(cmd.contains("\"r\":20"))
    }

    @Test
    fun signalProcessorCountsSamplesGapsAndReset() {
        val p = SignalProcessor()
        p.setNominalPeriod(60)
        p.onFrame(10)
        var t = 1000L
        repeat(100) {
            p.addSample(0.0, 0.0, 1.0, t)
            t += 60
        }
        assertEquals(100L, p.samples())
        assertEquals(1L, p.frames())
        assertEquals(0L, p.gaps())
        t += 5000
        p.addSample(0.0, 0.0, 1.0, t)
        assertEquals(1L, p.gaps())
        p.reset()
        assertEquals(0L, p.samples())
    }

    @Test
    fun csvRecorderWritesHeadersAndRows() {
        val dir = File(System.getProperty("java.io.tmpdir"), "sf-csv-test-" + System.nanoTime())
        val rec = CsvRecorder()
        val f = rec.start(dir)
        val line = CsvRecorder.formatRow(1000L, 1L, 1.0, -0.5, 0.25, 1.1456, 0.1, -0.2, 0.3, 4, "静止")
        rec.writeLine(line)
        rec.stop()
        val text = f.readText()
        assertTrue(text.startsWith("# sensor-forward session, protocol v1"))
        assertTrue(text.contains("device_time_ms,seq,x_g"))
        assertTrue(text.contains("1000,1,1.0000,-0.5000,0.2500,1.1456,0.1000,-0.2000,0.3000,4,静止"))
        dir.deleteRecursively()
    }

    @Test
    fun networkForwarderStreamsOverTcp() {
        val server = ServerSocket(0)
        val port = server.localPort
        val got = StringBuilder()
        val done = CountDownLatch(1)
        val t = Thread {
            try {
                server.soTimeout = 5000
                val client = server.accept()
                BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8)).use { br ->
                    var line: String?
                    while (true) {
                        line = br.readLine() ?: break
                        got.append(line).append('\n')
                        if (line == "row-1") break
                    }
                }
                client.close()
            } catch (_: Exception) {
            } finally {
                done.countDown()
            }
        }
        t.isDaemon = true
        t.start()
        val fwd = NetworkForwarder()
        assertTrue(fwd.start(NetworkForwarder.Config(NetworkForwarder.Transport.TCP, "127.0.0.1", port)))
        // Wait until connected, then send
        val deadline = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < deadline && fwd.stats().state != "CONNECTED") Thread.sleep(20)
        assertEquals("CONNECTED", fwd.stats().state)
        fwd.sendChunk("row-1\n")
        assertTrue(done.await(3, TimeUnit.SECONDS))
        fwd.stop()
        server.close()
        val s = got.toString()
        assertTrue(s.contains("# sensor-forward stream v1.1"))
        assertTrue(s.contains("row-1"))
        assertTrue(fwd.stats().chunks >= 2)
    }

    @Test
    fun networkForwarderStreamsOverUdp() {
        val receiver = DatagramSocket(0)
        receiver.soTimeout = 4000
        val port = receiver.localPort
        val chunks = ArrayList<String>()
        val t = Thread {
            try {
                val buf = ByteArray(65535)
                repeat(2) {
                    val p = DatagramPacket(buf, buf.size)
                    receiver.receive(p)
                    chunks.add(String(p.data, p.offset, p.length, StandardCharsets.UTF_8))
                }
            } catch (_: Exception) {
            }
        }
        t.isDaemon = true
        t.start()
        val fwd = NetworkForwarder()
        assertTrue(fwd.start(NetworkForwarder.Config(NetworkForwarder.Transport.UDP, "127.0.0.1", port)))
        val deadline = System.currentTimeMillis() + 2000
        while (System.currentTimeMillis() < deadline && fwd.stats().state != "CONNECTED") Thread.sleep(20)
        fwd.sendChunk("row-a,1,2\nrow-b,3,4\n")
        t.join(4000)
        fwd.stop()
        receiver.close()
        assertEquals(2, chunks.size)
        assertTrue(chunks[0].startsWith("# sensor-forward stream v1.1"))
        assertTrue(chunks[1].contains("row-a,1,2"))
        assertTrue(chunks[1].contains("row-b,3,4"))
    }

    @Test
    fun autoRangeScalesToWindowPeakWithHeadroomAndFloor() {
        // empty / tiny signals keep the 0.25 g floor
        assertEquals(0.25f, com.sensorforward.gesture.sensor.AutoRange.forValues(FloatArray(0)), 1e-6f)
        assertEquals(0.25f, com.sensorforward.gesture.sensor.AutoRange.forValues(floatArrayOf(0.01f, -0.02f)), 1e-6f)
        // 1.0 g peak -> 1.15 g range
        assertEquals(1.15f, com.sensorforward.gesture.sensor.AutoRange.forValues(floatArrayOf(0.2f, -1.0f, 0.5f)), 1e-6f)
        // 3.0 g peak -> 3.45 g range
        assertEquals(3.45f, com.sensorforward.gesture.sensor.AutoRange.forValues(floatArrayOf(-3.0f, 1.0f)), 1e-6f)
        // sub-window selection ignores samples outside [from, from+count)
        val arr = floatArrayOf(9.0f, -1.0f, 0.5f, 8.0f)
        assertEquals(1.15f, com.sensorforward.gesture.sensor.AutoRange.forValues(arr, 1, 2), 1e-6f)
    }

    @Test
    fun networkForwarderRejectsInvalidConfig() {
        val fwd = NetworkForwarder()
        assertTrue(!fwd.start(NetworkForwarder.Config(NetworkForwarder.Transport.UDP, "", 9000)))
        assertTrue(!fwd.start(NetworkForwarder.Config(NetworkForwarder.Transport.UDP, "127.0.0.1", 70000)))
        assertTrue(!fwd.start(NetworkForwarder.Config(NetworkForwarder.Transport.OFF, "127.0.0.1", 9000)))
    }
}
