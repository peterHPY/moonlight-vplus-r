package com.limelight.binding.input.haptics

import android.content.Context
import android.hardware.usb.UsbManager
import com.limelight.binding.input.driver.UsbWaveformBackends
import com.limelight.binding.input.driver.wireless.dualsense.AndroidBluetoothHidHostTransport
import com.limelight.binding.input.driver.wireless.dualsense.DirectDualSenseBluetoothOutput

/** Shared pre-launch hint for host-gamepad selection and session PCM negotiation. */
internal object WaveformHapticsDevices {
    /**
     * @param razerHapticsEnabled the Razer Kishi 0x0E takeover switch. When the user
     * turns client-side Kishi haptics off nothing can render authored PCM, so the
     * session must not advertise LI_CCAP_DS5_HAPTICS_PCM (the host would otherwise
     * stream raw PCM that is silently dropped).
     */
    fun hasEligibleController(context: Context, allowExperimental: Boolean, directBluetooth: Boolean,
                              razerHapticsEnabled: Boolean = true): Boolean {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
        if (razerHapticsEnabled && RazerKishiHdHapticsDetector.present(usbManager)) return true
        return UsbWaveformBackends.hasEligibleController(usbManager, allowExperimental) ||
            (allowExperimental && directBluetooth && AndroidBluetoothHidHostTransport.isAvailable(context) &&
                DirectDualSenseBluetoothOutput.hasWaveformCandidate())
    }
}
