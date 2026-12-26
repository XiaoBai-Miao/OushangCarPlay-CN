package com.shilapi.xcertplay.media

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Cheap PCM-energy test for the navigation channel.
 *
 * A successful AudioTrack.write only proves that bytes were queued. Some CarPlay navigation
 * streams keep writing digital silence / very low-level keepalive PCM long after a prompt (or
 * with no prompt at all). Those chunks must not extend the guidance tail, request navigation
 * focus, or hold the steering-wheel volume keys on the navigation stream.
 *
 * CarPlay tracks here are signed 16-bit little-endian PCM. We measure AC RMS across every
 * written sample and subtract each chunk's DC mean, so digital zero and a constant DC offset
 * both measure as silence. The threshold is deliberately conservative: -48 dBFS RMS is already
 * very quiet PCM, while decoded silence / dither is far below it. This is an energy gate, not a
 * perceptual audibility model; the logged rmsDb allows calibration from a real drive.
 */
object NavigationPcmGate {
    const val MIN_RMS = 0.004f
    const val MIN_RMS_DBFS = -48f
    private const val SILENCE_DBFS = -180f

    /**
     * Returns normalized AC RMS (full-scale sine = 1/sqrt(2)) for signed 16-bit little-endian PCM
     * in data[offset until offset+length]. Never reads outside that range.
     */
    fun measureRms(data: ByteArray, offset: Int, length: Int): Float {
        if (offset < 0 || length < 2 || offset >= data.size) return 0f
        val end = minOf(data.size, offset + length)
        var sum = 0L
        var sumSquares = 0.0
        var samples = 0
        var i = offset
        while (i + 1 < end) {
            val raw = (data[i].toInt() and 0xFF) or (data[i + 1].toInt() shl 8)
            val sample = raw.toShort().toInt()
            sum += sample
            sumSquares += sample.toDouble() * sample.toDouble()
            samples++
            i += 2
        }
        if (samples == 0) return 0f
        val mean = sum.toDouble() / samples
        val variance = (sumSquares / samples - mean * mean).coerceAtLeast(0.0)
        return (sqrt(variance) / 32_768.0).toFloat()
    }

    fun isAudible(rms: Float): Boolean = rms.isFinite() && rms >= MIN_RMS

    fun dbfs(rms: Float): Float =
        if (!rms.isFinite() || rms <= 1e-9f) SILENCE_DBFS else (20.0 * log10(rms.toDouble())).toFloat()
}
