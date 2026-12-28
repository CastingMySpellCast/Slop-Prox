package dev.proxmark.pocket

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlin.math.roundToInt

/**
 * Tactile antenna coupling radar for live `lf tune` and `hf tune` sessions.
 *
 * When a tag/fob enters the Proxmark RF field, coil voltage drops relative to the unloaded
 * peak. This helper translates coupling drop into rate-limited haptic pulses whose cadence
 * and amplitude scale smoothly with coupling strength so operators can align tiny LF/HF
 * coils by feel without watching the screen.
 */
class AntennaHaptics(private val context: Context) {
    private var lastPulseMs = 0L

    fun onReading(latestMv: Int, peakMv: Int, enabled: Boolean) {
        if (!enabled || peakMv < 4_000 || latestMv <= 0 || latestMv >= peakMv) return
        val dropMv = peakMv - latestMv
        val dropFraction = dropMv.toFloat() / peakMv.toFloat()
        // Ignore minor ambient noise (< 8% drop or < 1.5 V)
        if (dropMv < 1_500 || dropFraction < 0.08f) return

        val strength = ((dropFraction - 0.08f) / 0.45f).coerceIn(0.1f, 1f)
        val minIntervalMs = (380L - (strength * 270f).roundToInt()).coerceIn(110L, 380L)
        val now = System.currentTimeMillis()
        if (now - lastPulseMs < minIntervalMs) return
        lastPulseMs = now

        val durationMs = (16L + (strength * 24f).roundToInt()).coerceIn(16L, 40L)
        val amplitude = (55 + (strength * 190f).roundToInt()).coerceIn(55, 245)
        pulse(durationMs, amplitude)
    }

    private fun pulse(durationMs: Long, amplitude: Int) {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            if (!vibrator.hasVibrator()) return
            val effect = if (vibrator.hasAmplitudeControl()) {
                VibrationEffect.createOneShot(durationMs, amplitude)
            } else {
                VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE)
            }
            vibrator.vibrate(effect)
        }
    }
}
