package com.limelight.binding.input.haptics

import android.annotation.SuppressLint
import com.limelight.LimeLog
import com.limelight.nvstream.Ds5HapticsPcmFrame

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * v32：DS5「命令侧」触感 PCM 落盘。
 *
 * v24/v31 的 PCM dump 挂在 Kishi 0x0E 编码器里，只有插着 Kishi 时才能录；
 * 这里改挂在 ControllerHandler.handleDs5HapticsPcm() 的入口，于是：
 *  - 插 DS5 时能录到主机送给 DS5 触感通道的原始 PCM（与 DS5 IMU CSV 对齐后
 *    可算 DS5 执行器传递函数 H_ds5）；
 *  - 插 Kishi 时也可用（同时 Kishi 编码器自己的 dump 仍可用）。
 *
 * 格式固定：48 kHz / 16 bit / stereo（左、右触感声道），WAV 头在 stop 时回填。
 */
internal object Ds5CommandPcmDump {
    private const val TAG = "Ds5CmdPcmDump"
    private const val SAMPLE_RATE = 48_000

    private val lock = Any()
    private var out: BufferedOutputStream? = null
    private var file: File? = null
    private var dataBytes = 0L
    private var limitBytes = 0L
    private val buffer = ByteArray(8192)
    private var bufPos = 0
    private var t0Ms = 0L

    fun start(target: File, maxSeconds: Int = 60): Boolean {
        synchronized(lock) {
            if (out != null) return false
            target.parentFile?.mkdirs()
            val stream = runCatching {
                BufferedOutputStream(FileOutputStream(target), 64 * 1024)
            }.getOrNull() ?: run {
                LimeLog.warning("$TAG: 无法创建文件 ${target.absolutePath}")
                return false
            }
            runCatching { writeHeader(stream) }.onFailure {
                runCatching { stream.close() }
                LimeLog.warning("$TAG: 写 WAV 头失败 ${it.message}")
                return false
            }
            out = stream
            file = target
            dataBytes = 0
            limitBytes = SAMPLE_RATE.toLong() * 2 * 2 * maxSeconds
            bufPos = 0
            t0Ms = android.os.SystemClock.elapsedRealtime()
            LimeLog.info("$TAG: DS5 命令 PCM dump 开始 ${target.absolutePath}" +
                "（最长 ${maxSeconds}s，48kHz/16bit/stereo）t0Ms=$t0Ms")
            return true
        }
    }

    fun stop(): String? {
        synchronized(lock) {
            val stream = out ?: return null
            out = null
            val f = file
            file = null
            flushLocked()
            runCatching { stream.flush(); stream.close() }
            patchHeader(f, dataBytes)
            val frames = dataBytes / 4
            LimeLog.info("$TAG: DS5 命令 PCM dump 完成 frames=$frames bytes=$dataBytes " +
                "file=${f?.absolutePath}")
            return "frames=$frames bytes=$dataBytes file=${f?.absolutePath}"
        }
    }

    fun isActive(): Boolean = synchronized(lock) { out != null }

    /** 每个 DS5 触感 PCM 帧调用；未录制或格式不符时直接返回。 */
    fun offer(frame: Ds5HapticsPcmFrame) {
        synchronized(lock) {
            val stream = out ?: return
            val ch = frame.channelCount.toInt()
            if (frame.sampleRate != SAMPLE_RATE || frame.bitsPerSample.toInt() != 16 || ch < 2) {
                return
            }
            val leftIndex = if (ch >= 4) 2 else 0
            val rightIndex = if (ch >= 4) 3 else 1
            val frames = minOf(frame.frameCount, frame.pcm.size / (2 * ch))
            for (i in 0 until frames) {
                val base = i * ch * 2
                appendS16(stream, readS16(frame.pcm, base + leftIndex * 2))
                appendS16(stream, readS16(frame.pcm, base + rightIndex * 2))
            }
        }
    }

    private fun readS16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) or (b[off + 1].toInt() shl 8)).toShort().toInt()

    private fun appendS16(stream: BufferedOutputStream, v: Int) {
        if (bufPos >= buffer.size) flushLocked()
        buffer[bufPos++] = (v and 0xFF).toByte()
        buffer[bufPos++] = ((v shr 8) and 0xFF).toByte()
        dataBytes += 2
        if (dataBytes >= limitBytes) {
            LimeLog.info("$TAG: DS5 命令 PCM dump 达到时长上限，自动停止")
            stop()
        } else if (bufPos >= buffer.size - 4) {
            flushLocked()
        }
    }

    private fun flushLocked() {
        val stream = out ?: return
        if (bufPos == 0) return
        runCatching { stream.write(buffer, 0, bufPos) }.onFailure {
            LimeLog.warning("$TAG: 写入失败 ${it.message}")
            out = null
        }
        bufPos = 0
    }

    private fun writeHeader(out: java.io.OutputStream) {
        val header = ByteArray(44)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(header, 0)
        putLe32(header, 4, 36)       // 回填时改为 36 + dataBytes
        "WAVE".toByteArray(Charsets.US_ASCII).copyInto(header, 8)
        "fmt ".toByteArray(Charsets.US_ASCII).copyInto(header, 12)
        putLe32(header, 16, 16)
        putLe16(header, 20, 1)       // PCM
        putLe16(header, 22, 2)       // channels
        putLe32(header, 24, SAMPLE_RATE)
        putLe32(header, 28, SAMPLE_RATE * 2 * 2)
        putLe16(header, 32, 4)
        putLe16(header, 34, 16)
        "data".toByteArray(Charsets.US_ASCII).copyInto(header, 36)
        putLe32(header, 40, 0)
        out.write(header)
    }

    @SuppressLint("Recycle")
    private fun patchHeader(f: File?, bytes: Long) {
        if (f == null) return
        runCatching {
            RandomAccessFile(f, "rw").use { raf ->
                raf.seek(4)
                raf.write(le32(36 + bytes))
                raf.seek(40)
                raf.write(le32(bytes))
            }
        }.onFailure {
            LimeLog.warning("$TAG: 回填 WAV 头失败 ${it.message}")
        }
    }

    private fun putLe16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v shr 8) and 0xFF).toByte()
    }

    private fun putLe32(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v shr 8) and 0xFF).toByte()
        b[off + 2] = ((v shr 16) and 0xFF).toByte()
        b[off + 3] = ((v shr 24) and 0xFF).toByte()
    }

    private fun le32(v: Long): ByteArray {
        val b = ByteArray(4)
        b[0] = (v and 0xFF).toByte()
        b[1] = ((v shr 8) and 0xFF).toByte()
        b[2] = ((v shr 16) and 0xFF).toByte()
        b[3] = ((v shr 24) and 0xFF).toByte()
        return b
    }
}
