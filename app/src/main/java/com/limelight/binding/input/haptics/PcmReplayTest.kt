package com.limelight.binding.input.haptics

import com.limelight.LimeLog
import com.limelight.nvstream.Ds5HapticsPcmFrame
import java.io.File

/**
 * v42：把一段真实游戏 PCM（48 kHz / 16 bit / stereo 裸流）原样回放。
 *
 * 两种目标：
 *  - mode="ds5"   ：直接注入 DS5 的 USB 触感通道（DualSenseUsbHapticsSink），配合平板加速度计
 *                   测出 DS5 对“真实落地波形”的实际加速度包络（真值）。
 *  - mode="kishi" ：喂进 0x0E 编码器（RazerKishiHapticsSink0E.submit），走与主机串流完全相同的
 *                   编码/发送路径，测出同一段 PCM 在 Kishi 上的实际加速度包络。
 *
 * 两条包络逐事件对比（能量、起振、衰减、峰值）即可把“频率对齐”升级为“波形/包络对齐”。
 */
internal object PcmReplayTest {
    private const val TAG = "PcmReplay"
    private const val SAMPLE_RATE = 48000
    private const val FRAME_MS = 10
    private const val FRAME_SAMPLES = SAMPLE_RATE * FRAME_MS / 1000 // 480
    private const val CHANNELS = 2
    private const val FRAME_BYTES = FRAME_SAMPLES * CHANNELS * 2

    private val lock = Any()

    @Volatile
    private var running = false
    private var thread: Thread? = null

    /**
     * @param mode  "ds5" 或 "kishi"
     * @param path  设备上的裸 PCM 文件路径（16 bit LE、stereo、48 kHz）
     * @param gain  线性增益（1.0 = 原始电平）
     * @param loops 循环次数
     */
    fun start(mode: String, path: String, gain: Double, loops: Int): Boolean {
        val file = File(path)
        if (!file.isFile) {
            LimeLog.warning("$TAG: 回放文件不存在 $path")
            return false
        }
        val data = try {
            file.readBytes()
        } catch (e: Exception) {
            LimeLog.warning("$TAG: 读取回放文件失败 $path: ${e.message}")
            return false
        }
        if (data.size < FRAME_BYTES) {
            LimeLog.warning("$TAG: 回放文件过短 bytes=${data.size}")
            return false
        }

        val useDs5 = mode == "ds5"
        val ds5Sink = if (useDs5) DualSenseUsbHapticsSink.debugActive else null
        if (useDs5 && ds5Sink == null) {
            LimeLog.warning("$TAG: DS5 触感 sink 未就绪（未串流或 DS5 未接管），忽略回放")
            return false
        }
        val kishiSink = if (useDs5) null else RazerKishiFeatureHub.getInstance().debugSink()
        if (!useDs5 && kishiSink == null) {
            LimeLog.warning("$TAG: 0x0E 链路未接管（未串流或 Kishi 未连接），忽略回放")
            return false
        }

        stop()
        if (useDs5) {
            // 与 Ds5HapticTest 相同：重置诊断计数并绕过序号去重，避免主机触感帧干扰回放帧。
            DualSenseUsbHapticsSink.debugSubmitted = 0
            DualSenseUsbHapticsSink.debugAccepted = 0
            DualSenseUsbHapticsSink.debugDroppedInactive = 0
            DualSenseUsbHapticsSink.debugFramesOut = 0
            DualSenseUsbHapticsSink.debugBypassSequence = true
        }

        synchronized(lock) {
            running = true
            val totalFrames = data.size / FRAME_BYTES
            val loopCount = loops.coerceAtLeast(1)
            thread = Thread({
                LimeLog.info(
                    "$TAG: 回放开始 mode=$mode file=$path bytes=${data.size} " +
                        "frames=$totalFrames gain=$gain loops=$loopCount"
                )
                var seq = 0
                var sent = 0
                val t0 = System.nanoTime()
                try {
                    for (loop in 0 until loopCount) {
                        if (!running) break
                        for (f in 0 until totalFrames) {
                            if (!running) break
                            val due = t0 + sent.toLong() * FRAME_MS * 1_000_000L
                            val waitNs = due - System.nanoTime()
                            if (waitNs > 0L) {
                                Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
                            }
                            val pcm = ByteArray(FRAME_BYTES)
                            val base = f * FRAME_BYTES
                            for (i in 0 until FRAME_SAMPLES) {
                                val off = base + i * 4
                                val l = (readS16(data, off) * gain).toInt().coerceIn(-32768, 32767)
                                val r = (readS16(data, off + 2) * gain).toInt().coerceIn(-32768, 32767)
                                val o = i * 4
                                pcm[o] = (l and 0xFF).toByte()
                                pcm[o + 1] = ((l shr 8) and 0xFF).toByte()
                                pcm[o + 2] = (r and 0xFF).toByte()
                                pcm[o + 3] = ((r shr 8) and 0xFF).toByte()
                            }
                            val frame = Ds5HapticsPcmFrame(
                                0, 0, seq, 0L, SAMPLE_RATE, FRAME_SAMPLES,
                                CHANNELS.toByte(), 16, pcm
                            )
                            if (useDs5) ds5Sink!!.submit(frame) else kishiSink!!.submit(frame)
                            seq++
                            sent++
                            if (sent % 1000 == 0) {
                                LimeLog.info("$TAG: 回放进度 sent=$sent/$totalFrames loop=$loop")
                            }
                        }
                    }
                } catch (e: InterruptedException) {
                    // 被 stop() 打断
                } finally {
                    DualSenseUsbHapticsSink.debugBypassSequence = false
                    running = false
                    if (useDs5) {
                        LimeLog.info(
                            "$TAG: 回放结束 mode=ds5 frames=$sent " +
                                "submitted=${DualSenseUsbHapticsSink.debugSubmitted} " +
                                "accepted=${DualSenseUsbHapticsSink.debugAccepted} " +
                                "droppedInactive=${DualSenseUsbHapticsSink.debugDroppedInactive} " +
                                "framesOut=${DualSenseUsbHapticsSink.debugFramesOut}"
                        )
                    } else {
                        LimeLog.info("$TAG: 回放结束 mode=kishi frames=$sent")
                    }
                }
            }, "pcm-replay-test").apply { start() }
        }
        return true
    }

    fun stop() {
        running = false
        val t = synchronized(lock) { thread.also { thread = null } }
        if (t != null && t.isAlive) {
            runCatching { t.join(300L) }
        }
    }

    fun isRunning(): Boolean = running

    private fun readS16(data: ByteArray, off: Int): Int {
        if (off + 1 >= data.size) return 0
        return ((data[off].toInt() and 0xFF) or (data[off + 1].toInt() shl 8)).toShort().toInt()
    }
}
