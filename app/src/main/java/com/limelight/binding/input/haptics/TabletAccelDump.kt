package com.limelight.binding.input.haptics

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.limelight.LimeLog
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter

/**
 * v33：把平板自带加速度计（lsm6dsv，约 486-500 Hz）落盘成 CSV。
 *
 * 与 Kishi 扫频标定用的是同一个传感器。配合 [Ds5HapticTest] 的合成激励，
 * 用来测 DS5 的振动传函 H_ds5（主机 PCM -> 平板测到的加速度）。
 *
 * CSV 列：t_us（elapsedRealtimeNanos/1000）, ax, ay, az（m/s^2）, gx, gy, gz（rad/s）
 *
 * v46：同时注册陀螺仪。加速度计给出测点线加速度，陀螺仪给出平板角速度；离线可用刚体
 * 运动学 a_meas = a_com + α×r + ω×(ω×r) 把测点的旋转项扣除，折算到质心/质心平移，
 * 从而把「夹持位测量」近似折算成「屏幕中心测量」，用来抵消 Kishi 夹持位和 DS5 平放位
 * 之间的一部分几何差异（接触耦合差异无法靠几何消除）。
 */
internal object TabletAccelDump : SensorEventListener {
    private const val TAG = "TabletAccel"
    private const val MAX_SECONDS = 120
    private const val REQUEST_PERIOD_US = 2000 // 请求 500 Hz，实际约 486 Hz
    private const val FLUSH_EVERY = 128

    private val lock = Any()
    private var writer: BufferedWriter? = null
    private var file: File? = null
    private var sensorManager: SensorManager? = null
    private var handlerThread: HandlerThread? = null
    private var gyroSensor: Sensor? = null
    private var lastGx = 0.0
    private var lastGy = 0.0
    private var lastGz = 0.0
    private var gyroRows = 0L
    private var rows = 0L
    private var limitRows = 0L
    private var flushedRows = 0L
    private var startedAtMs = 0L

    fun start(context: Context, file: File, maxSeconds: Int = MAX_SECONDS): Boolean = synchronized(lock) {
        stopLocked()
        val mgr = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        if (mgr == null) {
            LimeLog.warning("$TAG: 没有 SensorManager，无法录制平板加速度")
            return false
        }
        val sensor = mgr.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (sensor == null) {
            LimeLog.warning("$TAG: 没有加速度计，无法录制平板加速度")
            return false
        }
        val gyro = mgr.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val thread = HandlerThread("TabletAccelDump").apply { start() }
        val out = BufferedWriter(FileWriter(file, false), 1 shl 16)
        out.write("t_us,ax,ay,az,gx,gy,gz\n")
        writer = out
        this.file = file
        sensorManager = mgr
        handlerThread = thread
        gyroSensor = gyro
        gyroRows = 0
        lastGx = 0.0
        lastGy = 0.0
        lastGz = 0.0
        rows = 0
        flushedRows = 0
        limitRows = maxSeconds.toLong() * 480L
        startedAtMs = SystemClock.elapsedRealtime()
        val handler = Handler(thread.looper)
        val ok = mgr.registerListener(this, sensor, REQUEST_PERIOD_US, handler)
        val gyroOk = gyro != null && mgr.registerListener(this, gyro, REQUEST_PERIOD_US, handler)
        if (!ok) {
            stopLocked()
            return false
        }
        LimeLog.info("$TAG: 平板加速度计 dump 开始 ${file.name} 最长 ${maxSeconds}s 陀螺=${if (gyroOk) "有(6轴)" else "无(仅3轴)"}")
        true
    }

    fun stop(): String? = synchronized(lock) { stopLocked() }

    fun isActive(): Boolean = synchronized(lock) { writer != null }

    private fun stopLocked(): String? {
        val mgr = sensorManager
        val thread = handlerThread
        val out = writer
        val f = file
        val n = rows
        val ms = if (startedAtMs > 0L) SystemClock.elapsedRealtime() - startedAtMs else 0L
        writer = null
        file = null
        sensorManager = null
        handlerThread = null
        gyroSensor = null
        if (mgr != null) runCatching { mgr.unregisterListener(this) }
        if (out != null) runCatching { out.flush(); out.close() }
        if (thread != null) runCatching { thread.quitSafely() }
        startedAtMs = 0L
        if (f == null) return null
        val result = "$n rows / ${ms}ms gyro=$gyroRows -> ${f.absolutePath}"
        LimeLog.info("$TAG: 平板加速度计 dump 完成 $result")
        return result
    }

    override fun onSensorChanged(event: SensorEvent) {
        synchronized(lock) {
            val out = writer ?: return
            val type = event.sensor.type
            if (type == Sensor.TYPE_GYROSCOPE) {
                lastGx = event.values[0].toDouble()
                lastGy = event.values[1].toDouble()
                lastGz = event.values[2].toDouble()
                gyroRows++
                return
            }
            if (type != Sensor.TYPE_ACCELEROMETER) return
            val tUs = SystemClock.elapsedRealtimeNanos() / 1000L
            out.write("$tUs,${event.values[0]},${event.values[1]},${event.values[2]},$lastGx,$lastGy,$lastGz\n")
            rows++
            if (rows - flushedRows >= FLUSH_EVERY) {
                runCatching { out.flush() }
                flushedRows = rows
            }
            if (limitRows > 0L && rows >= limitRows) stopLocked()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // 不需要
    }
}
