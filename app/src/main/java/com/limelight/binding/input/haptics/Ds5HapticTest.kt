package com.limelight.binding.input.haptics

import com.limelight.LimeLog
import com.limelight.nvstream.Ds5HapticsPcmFrame

/**
 * v33：绕过主机，直接给活动中的 DS5 触感 sink 注入合成 PCM（单音 / 对数扫频）。
 *
 * 激励与 [TabletAccelDump] 的平板加速度计配合，用来测 DS5 的振动传函
 * H_ds5（主机命令 PCM -> 平板测到的加速度），这是此前没用外部传感器测过的。
 */
internal object Ds5HapticTest {
    private const val TAG = "Ds5HapticTest"
    private const val SAMPLE_RATE = 48000
    private const val FRAME_MS = 10
    private const val FRAME_SAMPLES = SAMPLE_RATE * FRAME_MS / 1000 // 480
    private const val FADE_MS = 20

    private val lock = Any()

    @Volatile
    private var running = false
    private var thread: Thread? = null

    /**
     * 开始合成注入。
     *
     * @param mode "sweep"（对数扫频 [startHz] -> [endHz]）或 "tone"（固定 [hz]）
     * @param amp  0..1 的幅度（0.35 约 -9 dBFS）
     */
    fun start(
        mode: String,
        startHz: Double,
        endHz: Double,
        hz: Double,
        durationMs: Int,
        amp: Double
    ): Boolean {
        val sink = DualSenseUsbHapticsSink.debugActive
        if (sink == null) {
            LimeLog.warning("$TAG: DS5 触感 sink 未就绪（未串流或 DS5 未接管），忽略合成激励")
            return false
        }
        stop()
        LimeLog.info("$TAG: 注入目标 sink active=${sink.isOperational}")
        // v33c：重置诊断计数并绕过序号去重，否则主机触感帧会让测试帧被当成重复帧丢弃。
        DualSenseUsbHapticsSink.debugSubmitted = 0
        DualSenseUsbHapticsSink.debugAccepted = 0
        DualSenseUsbHapticsSink.debugDroppedInactive = 0
        DualSenseUsbHapticsSink.debugFramesOut = 0
        DualSenseUsbHapticsSink.debugBypassSequence = true
        synchronized(lock) {
            running = true
            val frameCount = (durationMs / FRAME_MS).coerceAtLeast(1)
            val fadeFrames = (FADE_MS / FRAME_MS).coerceAtLeast(1)
            val sweep = mode == "sweep"
            thread = Thread({
                LimeLog.info(
                    "$TAG: 合成激励开始 mode=$mode start=${startHz}Hz end=${endHz}Hz " +
                        "hz=${hz}Hz dur=${durationMs}ms amp=$amp"
                )
                var seq = 0
                val t0 = System.nanoTime()
                try {
                    while (running && seq < frameCount) {
                        val due = t0 + seq.toLong() * FRAME_MS * 1_000_000L
                        val waitNs = due - System.nanoTime()
                        if (waitNs > 0L) {
                            Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
                        }
                        if (!running) break
                        val ratio = if (frameCount <= 1) 1.0 else seq.toDouble() / (frameCount - 1)
                        val freq = if (sweep) startHz * Math.pow(endHz / startHz, ratio) else hz
                        val pcm = ByteArray(FRAME_SAMPLES * 4)
                        for (i in 0 until FRAME_SAMPLES) {
                            val n = seq * FRAME_SAMPLES + i
                            val fade = when {
                                seq < fadeFrames -> (seq + 1).toDouble() / fadeFrames
                                seq >= frameCount - fadeFrames ->
                                    (frameCount - seq).toDouble().coerceAtLeast(0.0) / fadeFrames
                                else -> 1.0
                            }
                            val phase = 2.0 * Math.PI * freq * n / SAMPLE_RATE
                            val v = (Math.sin(phase) * amp * fade * 32767.0)
                                .toInt().coerceIn(-32768, 32767)
                            val off = i * 4
                            pcm[off] = (v and 0xFF).toByte()
                            pcm[off + 1] = ((v shr 8) and 0xFF).toByte()
                            pcm[off + 2] = pcm[off]
                            pcm[off + 3] = pcm[off + 1]
                        }
                        sink.submit(
                            Ds5HapticsPcmFrame(0, 0, seq, 0L, SAMPLE_RATE, FRAME_SAMPLES, 2, 16, pcm)
                        )
                        if (seq % 100 == 0) {
                            LimeLog.info("$TAG: 注入 seq=$seq freq=%.1fHz".format(freq))
                        }
                        seq++
                    }
                } catch (e: InterruptedException) {
                    // 被 stop() 打断
                } finally {
                    DualSenseUsbHapticsSink.debugBypassSequence = false
                    running = false
                    LimeLog.info(
                        "$TAG: 合成激励结束 frames=$seq sinkActive=${sink.isOperational} " +
                            "submitted=${DualSenseUsbHapticsSink.debugSubmitted} " +
                            "accepted=${DualSenseUsbHapticsSink.debugAccepted} " +
                            "droppedInactive=${DualSenseUsbHapticsSink.debugDroppedInactive} " +
                            "framesOut=${DualSenseUsbHapticsSink.debugFramesOut}"
                    )
                }
            }, "ds5-haptic-test").apply { start() }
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
}
