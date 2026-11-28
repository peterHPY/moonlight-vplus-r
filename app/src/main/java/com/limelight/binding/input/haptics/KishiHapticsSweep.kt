// SPDX-License-Identifier: GPL-3.0-only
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
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Kishi Ultra 0x0E 触感频响标定（v11）。
 *
 * 思路：让 [RazerKishiHapticsSink0E] 冻结在「固定幅度 + 固定频点」的手动帧上，
 * 用设备自身加速度计记录每个频点的振动强度，输出 CSV。之后据此反推
 * 执行器频响曲线（哪些频段强/弱），改写编码器的 EQ / 幅度归一化表。
 *
 * 触发（串流中，adb 广播）：
 * ```
 * adb shell am broadcast -a com.limelight.binding.input.driver.HAPTIC_SWEEP \
 *     --es mode freq --ei amp 40 --ei onMs 300 --ei gapMs 150 \
 *     --ei start 0 --ei end 127 --ei step 2
 * adb shell am broadcast -a com.limelight.binding.input.driver.HAPTIC_SWEEP_STOP
 * ```
 * 幅度线性度用 `--es mode amp --ei index 10 --ei ampStart 4 --ei ampEnd 60 --ei ampStep 4`。
 *
 * 注意：
 * - 采样率受设备上限限制（本机 lsm6dsv ≈ 480 Hz），>240 Hz 的频点只能测 RMS（能量），
 *   主频读数会混叠；幅度标定不受影响。
 * - 平板被 Kishi 夹持时加速度计测到的是整机结构耦合后的振动，作为相对频响是有效代理。
 */
internal class KishiHapticsSweep(
    context: Context,
    private val sink: RazerKishiHapticsSink0E
) : SensorEventListener {

    private companion object {
        const val TAG = "KishiSweep"
        const val SENSOR_PERIOD_US = 2000      // 申请 500 Hz，设备实际上限约 480 Hz
        const val SETTLE_MS = 100L             // 每档起振等待
        const val MAX_SAMPLES = 4096
        const val MIN_SAMPLES = 32
    }

    /** 一次扫频的参数。 */
    internal data class Params(
        val mode: String = "freq",
        val amp: Int = 40,
        val onMs: Int = 300,
        val gapMs: Int = 150,
        val startIndex: Int = 0,
        val endIndex: Int = 127,
        val step: Int = 1,
        val fixedIndex: Int = 10,
        val ampStart: Int = 4,
        val ampEnd: Int = 60,
        val ampStep: Int = 4
    )

    private class Sample(val tNs: Long, val x: Float, val y: Float, val z: Float)

    private class StepStats(
        val n: Int,
        val rateHz: Double,
        val rmsG: Double,
        val peakG: Double,
        val domHz: Double
    )

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accelerometer: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private val sensorThread = HandlerThread("KishiSweepSensor")
    private val sensorHandler: Handler

    private val sampleLock = Any()
    private val samples = ArrayList<Sample>(512)
    @Volatile private var capturing = false
    @Volatile private var stopped = false
    @Volatile private var running = false
    private var worker: Thread? = null

    init {
        sensorThread.start()
        sensorHandler = Handler(sensorThread.looper)
    }

    fun isRunning(): Boolean = running

    /** 启动扫频（后台线程执行，立即返回）。 */
    fun start(params: Params) {
        if (running) {
            LimeLog.warning("$TAG: 已在扫频中，忽略重复触发")
            return
        }
        val sensor = accelerometer
        if (sensor == null) {
            LimeLog.warning("$TAG: 设备没有加速度计，无法做频响标定")
            return
        }
        if (!sensorManager.registerListener(this, sensor, SENSOR_PERIOD_US, 0, sensorHandler)) {
            LimeLog.warning("$TAG: 加速度计注册失败")
            return
        }
        stopped = false
        running = true
        LimeLog.info("$TAG: 标定开始 mode=${params.mode} amp=${params.amp} on=${params.onMs}ms " +
            "gap=${params.gapMs}ms start=${params.startIndex} end=${params.endIndex} step=${params.step} " +
            "fixedIndex=${params.fixedIndex} ampRange=${params.ampStart}..${params.ampEnd}/${params.ampStep}")
        worker = Thread({ runLoop(params) }, "KishiSweep").apply {
            isDaemon = true
            start()
        }
    }

    /** 中止扫频（当前档结束后退出，并保证恢复 PCM 渲染）。 */
    fun stop() {
        stopped = true
        sink.clearManualFrame()
        worker?.interrupt()
    }

    // ------------------------------------------------------------------
    // 扫频主循环
    // ------------------------------------------------------------------

    private fun runLoop(params: Params) {
        val rows = ArrayList<String>()
        val startedAtMs = System.currentTimeMillis()
        val onMs = params.onMs.coerceIn(50, 3000)
        val gapMs = params.gapMs.coerceIn(0, 3000)
        try {
            val isAmpSweep = params.mode.equals("amp", ignoreCase = true)
            val steps = ArrayList<Pair<Int, Int>>()   // index to amp
            if (isAmpSweep) {
                val idx = params.fixedIndex.coerceIn(0, 127)
                var a = params.ampStart.coerceIn(1, 63)
                val end = params.ampEnd.coerceIn(a, 63)
                val step = params.ampStep.coerceAtLeast(1)
                while (a <= end) {
                    steps.add(idx to a)
                    a += step
                }
            } else {
                val amp = params.amp.coerceIn(1, 63)
                var i = params.startIndex.coerceIn(0, 127)
                val end = params.endIndex.coerceIn(i, 127)
                val step = params.step.coerceAtLeast(1)
                while (i <= end) {
                    steps.add(i to amp)
                    i += step
                }
            }
            if (steps.isEmpty()) {
                LimeLog.warning("$TAG: 扫频参数为空，未执行")
                return
            }
            val estimated = steps.size.toLong() * (SETTLE_MS + onMs + gapMs)
            LimeLog.info("$TAG: 扫频计划 steps=${steps.size} 预计耗时=${estimated}ms")

            var stepNo = 0
            for ((index, amp) in steps) {
                if (stopped) break
                stepNo++
                val idx = index.coerceIn(0, 127)
                val a = amp.coerceIn(0, 63)
                val expHz = sink.indexToHz(idx)
                sink.setManualFrame(a, idx, 10)
                SystemClock.sleep(SETTLE_MS)
                beginCapture()
                val t0 = SystemClock.elapsedRealtime()
                SystemClock.sleep(onMs.toLong())
                val chunk = endCapture()
                sink.clearManualFrame()
                val stats = analyze(chunk)
                rows.add(
                    "$stepNo,${if (isAmpSweep) "amp" else "freq"},$idx,${fmt(expHz, 1)},$a," +
                        "$onMs,$gapMs,${fmt(stats.rateHz, 1)},${stats.n}," +
                        "${fmt(stats.rmsG, 5)},${fmt(stats.peakG, 5)},${fmt(stats.domHz, 1)},$t0"
                )
                LimeLog.info("$TAG: STEP=$stepNo idx=$idx exp=${fmt(expHz, 0)}Hz amp=$a " +
                    "rms=${fmt(stats.rmsG, 4)}g peak=${fmt(stats.peakG, 4)}g " +
                    "dom=${fmt(stats.domHz, 1)}Hz n=${stats.n} rate=${fmt(stats.rateHz, 0)}Hz t=$t0")
                SystemClock.sleep(gapMs.toLong())
            }
        } catch (t: Throwable) {
            LimeLog.warning("$TAG: 扫频异常: ${t.message}")
        } finally {
            sink.clearManualFrame()
            capturing = false
            try {
                sensorManager.unregisterListener(this)
            } catch (_: Exception) {
            }
            running = false
            worker = null
            try {
                sensorThread.quitSafely()
            } catch (_: Exception) {
            }
            val file = writeCsv(params, rows, startedAtMs)
            LimeLog.info("$TAG: 标定结束 rows=${rows.size} csv=${file?.absolutePath ?: "写入失败"}")
        }
    }

    // ------------------------------------------------------------------
    // 传感器采集
    // ------------------------------------------------------------------

    private fun beginCapture() {
        synchronized(sampleLock) { samples.clear() }
        capturing = true
    }

    private fun endCapture(): List<Sample> {
        capturing = false
        synchronized(sampleLock) { return ArrayList(samples) }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null || !capturing) return
        if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        if (event.values.size < 3) return
        synchronized(sampleLock) {
            if (samples.size >= MAX_SAMPLES) return
            samples.add(Sample(event.timestamp, event.values[0], event.values[1], event.values[2]))
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    // ------------------------------------------------------------------
    // 统计
    // ------------------------------------------------------------------

    private fun analyze(chunk: List<Sample>): StepStats {
        val n = chunk.size
        if (n < MIN_SAMPLES) return StepStats(n, 0.0, 0.0, 0.0, 0.0)
        var sx = 0.0; var sy = 0.0; var sz = 0.0
        var sxx = 0.0; var syy = 0.0; var szz = 0.0
        for (s in chunk) {
            val x = s.x.toDouble(); val y = s.y.toDouble(); val z = s.z.toDouble()
            sx += x; sy += y; sz += z
            sxx += x * x; syy += y * y; szz += z * z
        }
        val mx = sx / n; val my = sy / n; val mz = sz / n
        val varx = (sxx / n - mx * mx).coerceAtLeast(0.0)
        val vary = (syy / n - my * my).coerceAtLeast(0.0)
        val varz = (szz / n - mz * mz).coerceAtLeast(0.0)
        val rms = sqrt(varx + vary + varz)
        var peak = 0.0
        for (s in chunk) {
            val dx = s.x - mx; val dy = s.y - my; val dz = s.z - mz
            val d = sqrt(dx * dx + dy * dy + dz * dz)
            if (d > peak) peak = d
        }
        val tFirst = chunk.first().tNs
        val tLast = chunk.last().tNs
        val rate = if (n > 1 && tLast > tFirst) (n - 1) * 1e9 / (tLast - tFirst) else 0.0
        val axis = when {
            varx >= vary && varx >= varz -> 0
            vary >= varz -> 1
            else -> 2
        }
        return StepStats(n, rate, rms, peak, dominantHz(chunk, rate, axis, mx, my, mz))
    }

    /** 在强轴上做 20…230 Hz 的 DFT 扫描取主频（>Nyquist 的值会混叠，仅参考）。 */
    private fun dominantHz(
        chunk: List<Sample>,
        rateHz: Double,
        axis: Int,
        mx: Double,
        my: Double,
        mz: Double
    ): Double {
        if (rateHz < 60.0) return 0.0
        val n = chunk.size
        val from = n / 4
        val to = n - n / 4
        if (to - from < MIN_SAMPLES) return 0.0
        val mean = when (axis) {
            0 -> mx
            1 -> my
            else -> mz
        }
        val maxHz = minOf(230.0, rateHz * 0.45)
        var bestHz = 0.0
        var bestMag = 0.0
        var f = 20.0
        while (f <= maxHz) {
            val w = 2.0 * Math.PI * f / rateHz
            var re = 0.0
            var im = 0.0
            var i = 0
            while (i < to - from) {
                val s = chunk[from + i]
                val v = (when (axis) {
                    0 -> s.x
                    1 -> s.y
                    else -> s.z
                }) - mean
                val ph = w * i
                re += v * cos(ph)
                im -= v * sin(ph)
                i++
            }
            val mag = re * re + im * im
            if (mag > bestMag) {
                bestMag = mag
                bestHz = f
            }
            f += 2.0
        }
        return bestHz
    }

    // ------------------------------------------------------------------
    // 输出
    // ------------------------------------------------------------------

    private fun writeCsv(params: Params, rows: List<String>, startedAtMs: Long): File? {
        return try {
            val dir = appContext.getExternalFilesDir(null) ?: appContext.filesDir
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(startedAtMs))
            val file = File(dir, "haptic_sweep_$stamp.csv")
            val sb = StringBuilder(rows.size * 64 + 256)
            sb.append("step,mode,index,index_hz,amp,on_ms,gap_ms,sensor_rate_hz,samples,rms_g,peak_g,dom_hz,t_ms\n")
            for (r in rows) {
                sb.append(r).append('\n')
            }
            sb.append("# params mode=${params.mode} amp=${params.amp} onMs=${params.onMs} gapMs=${params.gapMs} ")
            sb.append("start=${params.startIndex} end=${params.endIndex} step=${params.step} ")
            sb.append("fixedIndex=${params.fixedIndex} ampStart=${params.ampStart} ")
            sb.append("ampEnd=${params.ampEnd} ampStep=${params.ampStep}\n")
            file.writeText(sb.toString())
            file
        } catch (e: Exception) {
            LimeLog.warning("$TAG: CSV 写入失败: ${e.message}")
            null
        }
    }

    private fun fmt(v: Double, decimals: Int): String =
        String.format(Locale.US, "%.${decimals}f", v)
}
