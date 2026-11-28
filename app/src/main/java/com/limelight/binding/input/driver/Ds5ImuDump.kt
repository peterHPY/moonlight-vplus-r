package com.limelight.binding.input.driver

import android.os.SystemClock
import com.limelight.LimeLog

import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.Locale

/**
 * v31：DS5 自带 IMU（加速度 + 陀螺）落盘。
 *
 * 目的：建立「DS5 触感 PCM 命令 → 实际振动加速度」的传递函数（黄金参考），
 * 用来替代「主机命令 PCM」作为离线优化的参考信号，并校准 DS5 执行器自身
 * 的频响/饱和（我们此前从未测过 DS5 侧）。
 *
 * 数据来源：DualSenseInputReportParser（USB 报告 0x01，约 1 kHz）：
 *  - 加速度 ±4g（8192 LSB/g，1 LSB≈0.0012 m/s²），单位 m/s²；
 *  - 陀螺 ±2000°/s（1024 LSB/(°/s)），单位 °/s。
 *
 * CSV：t_us,ax,ay,az,gx,gy,gz
 * t_us = SystemClock.elapsedRealtimeNanos()/1000（微秒），与 PCM dump 日志里的
 * t0Ms 同一时间基，离线时可用两者对齐（PCM dump 与 IMU dump 可同时开）。
 *
 * 注意：该 IMU 在主板中央、不在握把表面，左右 VCM 的振动在 IMU 处叠加，
 * 且 ±4g 在强触感下会削顶——用于中低强度校准与传函拟合，不用于「完全复刻」。
 */
internal object Ds5ImuDump {
    private const val TAG = "Ds5ImuDump"
    private const val FLUSH_EVERY = 128

    private var writer: BufferedWriter? = null
    private var file: File? = null
    private var limitUs = 0L
    private var t0Us = 0L
    private var rows = 0L
    private var sinceFlush = 0
    private val sb = StringBuilder(96)

    @Synchronized
    fun start(file: File, maxSeconds: Int = 60): Boolean {
        stopLocked()
        file.parentFile?.mkdirs()
        val out = runCatching {
            BufferedWriter(OutputStreamWriter(FileOutputStream(file), Charsets.US_ASCII), 64 * 1024)
        }.getOrNull() ?: run {
            LimeLog.warning("$TAG: 无法创建文件 ${file.absolutePath}")
            return false
        }
        runCatching {
            out.write("t_us,ax,ay,az,gx,gy,gz\n")
            out.flush()
        }.onFailure {
            runCatching { out.close() }
            LimeLog.warning("$TAG: 写表头失败 ${it.message}")
            return false
        }
        writer = out
        this.file = file
        t0Us = SystemClock.elapsedRealtimeNanos() / 1000L
        limitUs = t0Us + maxSeconds * 1_000_000L
        rows = 0
        sinceFlush = 0
        LimeLog.info("$TAG: IMU dump 开始 ${file.absolutePath}（最长 ${maxSeconds}s，约 1kHz，" +
            "accel ±4g / gyro ±2000dps）t0Ms=${t0Us / 1000L}")
        return true
    }

    /** 供 DS5 输入线程在每个 USB 输入报告上调用；未录制时是空操作。 */
    fun record(ax: Float, ay: Float, az: Float, gx: Float, gy: Float, gz: Float) {
        synchronized(this) {
            val w = writer ?: return
            val nowUs = SystemClock.elapsedRealtimeNanos() / 1000L
            if (nowUs >= limitUs) {
                LimeLog.info("$TAG: IMU dump 达到时长上限，自动停止")
                stopLocked()
                return
            }
            sb.setLength(0)
            sb.append(nowUs - t0Us)
                .append(',')
                .append(String.format(Locale.US, "%.3f,%.3f,%.3f,%.2f,%.2f,%.2f", ax, ay, az, gx, gy, gz))
                .append('\n')
            runCatching { w.write(sb.toString()) }.onFailure {
                LimeLog.warning("$TAG: 写入失败 ${it.message}")
                stopLocked()
                return
            }
            rows++
            sinceFlush++
            if (sinceFlush >= FLUSH_EVERY) {
                sinceFlush = 0
                runCatching { w.flush() }
            }
        }
    }

    @Synchronized
    fun stop(): String? {
        val f = file
        val n = rows
        if (writer == null) return null
        stopLocked()
        return "$n rows -> ${f?.absolutePath}"
    }

    @Synchronized
    fun isActive(): Boolean = writer != null

    private fun stopLocked() {
        val w = writer ?: return
        writer = null
        val f = file
        file = null
        val n = rows
        runCatching {
            w.flush()
            w.close()
        }
        LimeLog.info("$TAG: IMU dump 完成 rows=$n file=${f?.absolutePath}")
    }
}
