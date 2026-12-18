package com.sensorforward.gesture.sensor

import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CsvRecorder {
    private var file: File? = null
    private var writer: BufferedWriter? = null
    private var openedAt = 0L
    var rows: Long = 0L
        private set

    val isRecording: Boolean get() = writer != null
    val durationMs: Long get() = if (openedAt == 0L) 0L else System.currentTimeMillis() - openedAt
    fun currentFile(): File? = file

    @Throws(IOException::class)
    fun start(dir: File): File {
        if (writer != null) return file ?: dir
        if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建目录: $dir")
        val f = File(dir, "sensor-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".csv")
        val w = BufferedWriter(FileWriter(f, false), 16384)
        w.write(HEADER_LINES)
        file = f
        writer = w
        rows = 0L
        openedAt = System.currentTimeMillis()
        return f
    }

    fun writeLine(line: String) {
        val w = writer ?: return
        try {
            w.write(line)
            w.write("\n")
            rows++
            if (rows % 200L == 0L) w.flush()
        } catch (_: IOException) {
            stop()
        }
    }

    fun stop() {
        val w = writer ?: return
        try {
            w.flush()
            w.close()
        } catch (_: IOException) {
        }
        writer = null
        openedAt = 0L
    }

    companion object {
        const val HEADER_LINES =
            "# sensor-forward session, protocol v1\n" +
                "# device_time_ms,seq,x_g,y_g,z_g,|a|_g,lin_x,lin_y,lin_z,steps,activity\n"

        const val STREAM_HEADER =
            "# sensor-forward stream v1.1, format=csv, fields=device_time_ms,seq,x_g,y_g,z_g,|a|_g,lin_x,lin_y,lin_z,steps,activity\n"

        fun formatRow(
            t: Long,
            seq: Long,
            x: Double,
            y: Double,
            z: Double,
            mag: Double,
            lx: Double,
            ly: Double,
            lz: Double,
            steps: Int,
            activity: String
        ): String = String.format(
            Locale.US, "%d,%d,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%d,%s",
            t, seq, x, y, z, mag, lx, ly, lz, steps, activity
        )
    }
}
