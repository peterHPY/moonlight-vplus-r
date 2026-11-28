/*
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Moonlight V+ — Razer Kishi Ultra port (Android).
 * Copyright (C) 2026 peterHPY
 *
 * Portions of this file are derived from AlkaidLab/moonlight-harmony (GPL-3.0),
 * entry/src/main/ets/service/usbdriver/RazerKishi*.ets.
 * The 0x0E output-report frame encoding is based on the protocol reverse
 * engineering published in Mokomis/rumblebridge (MIT, Copyright (c) 2026 Mokomis).
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free Software
 * Foundation, version 3. It is distributed WITHOUT ANY WARRANTY; see LICENSE.txt.
 */

package com.limelight.binding.input.haptics

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager

/**
 * Detects the Razer Kishi family's 0x0E "HD Haptics" interface.
 *
 * Upstream V+ assumes the Kishi PCM backend lives on interface 3 with a single
 * 64-byte output endpoint (`KishiUsbHapticProfile.probe`). Real hardware is
 * different: interface 3 is the 16-byte "Razer Protocol2.5" channel and the
 * haptics stream lives on interface 4 "Razer HD Haptics Specifications"
 * (interrupt OUT + interrupt IN, 64-byte packets).
 *
 * Because that mismatch makes `hasEligibleController()` false, the client never
 * advertises LI_CCAP_DS5_HAPTICS_PCM, so Sunshine keeps sending legacy rumble
 * and no authored PCM ever reaches the 0x0E synthesizer. This detector exists
 * only to fix that negotiation hint; the actual USB writes are performed by
 * [RazerKishiHapticsSink0E], which claims the interface itself. It deliberately
 * has no UsbWaveformBackends factory so it can never race the upstream sink.
 */
internal object RazerKishiHdHapticsDetector {

    private val RAZER_VENDOR_ID = 0x1532
    private val KISHI_PRODUCT_IDS = setOf(0x0719, 0x071a, 0x0721, 0x0724)
    private const val HD_HAPTICS_PACKET_SIZE = 64

    /** True when a Kishi with the 0x0E haptics interface is attached. */
    fun present(manager: UsbManager?): Boolean =
        manager?.deviceList?.values?.any { present(it) } == true

    fun present(device: UsbDevice): Boolean {
        if (device.vendorId != RAZER_VENDOR_ID || device.productId !in KISHI_PRODUCT_IDS) return false
        for (index in 0 until device.interfaceCount) {
            val iface = device.getInterface(index)
            if (iface.interfaceClass != UsbConstants.USB_CLASS_HID) continue
            var hasHapticsOut = false
            var hasHapticsIn = false
            for (epIndex in 0 until iface.endpointCount) {
                val endpoint = iface.getEndpoint(epIndex)
                if (endpoint.type != UsbConstants.USB_ENDPOINT_XFER_INT) continue
                if (endpoint.maxPacketSize != HD_HAPTICS_PACKET_SIZE) continue
                if (endpoint.direction == UsbConstants.USB_DIR_OUT) hasHapticsOut = true
                else hasHapticsIn = true
            }
            if (hasHapticsOut && hasHapticsIn) return true
        }
        return false
    }
}
