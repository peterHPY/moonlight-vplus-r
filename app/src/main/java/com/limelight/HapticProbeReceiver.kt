/*
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Moonlight V+ — Razer Kishi Ultra port (Android).
 * Copyright (C) 2026 peterHPY
 *
 * v64.1 调试辅助：离线编码探针。广播触发，把 48 kHz/2ch/16bit raw PCM 喂一遍
 * 官方数学链（不依赖串流、不依赖 USB），逐帧结果写到应用外部目录，供与
 * clean-room 参考实现逐帧对照。仅用于开发验证。
 */

package com.limelight

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.limelight.binding.input.haptics.RazerKishiOpenHapticsEncoder
import java.io.File

class HapticProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val pcmName = intent.getStringExtra("pcm") ?: return
        val outName = intent.getStringExtra("out") ?: (pcmName + ".probe.txt")
        val gain = intent.getDoubleExtra("gain", 1.0)
        val pending = goAsync()
        Thread {
            try {
                val dir = context.getExternalFilesDir(null) ?: context.filesDir
                val enc = RazerKishiOpenHapticsEncoder()
                enc.officialMathEnabled = true
                val n = enc.debugOfflineProbe(File(dir, pcmName), File(dir, outName), gain)
                LimeLog.info("HapticProbe: 完成 frames=$n pcm=$pcmName out=$outName")
            } catch (t: Throwable) {
                LimeLog.info("HapticProbe: 失败 $t")
            } finally {
                pending.finish()
            }
        }.start()
    }

    companion object {
        private const val ACTION = "com.limelight.vplus_debug.HAPTIC_PROBE"
    }
}
