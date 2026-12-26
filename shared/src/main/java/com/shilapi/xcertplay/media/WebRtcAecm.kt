package com.shilapi.xcertplay.media

import android.util.Log
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Software echo canceller built on WebRTC's AECM (acoustic echo cancellation, mobile edition).
 *
 * This is the algorithm the working reference app on this head unit uses (`libwm.so`,
 * `com.google.webrtc.juyou.apm.WebRtc.WebRtcAecm_*`). It removes the far-end call audio that the
 * cabin microphone picks up from the speakers - what the other party hears as their own echo when
 * the car's own Bluetooth phone path (and its hardware canceller) is not in use.
 *
 * AECM is a narrowband (8/16 kHz) 10 ms-block canceller while the CarPlay uplink is 48 kHz mono
 * with 20 ms frames. Each caller frame is therefore decimated to 16 kHz (anti-alias FIR), processed
 * as two 160-sample blocks, and interpolated back to 48 kHz. The band limit is inaudible on a phone
 * call: the cellular vocoder is narrowband anyway.
 *
 * The reference is the call downlink PCM from the sink's [EchoReference], read at the capture's own
 * timebase; [delayMs] tells AECM roughly how far the echo trails that reference. AECM refines the
 * estimate itself, so the value only has to be in the right region.
 */
internal class WebRtcAecm private constructor(
    private var handle: Long,
    private val inputRate: Int,
    override val frameSamples: Int,
    initialDelayMs: Int,
) : CallEchoCanceller {
    /** 48 kHz -> 16 kHz by a factor of three. */
    private val factor = inputRate / AECM_RATE
    private val halfRateSamples = frameSamples / factor
    private val blockSamples = AECM_RATE / 100
    private val blocks = halfRateSamples / blockSamples

    private val mic48 = ShortArray(frameSamples)
    private val reference48 = ShortArray(frameSamples)
    private val mic16 = ShortArray(halfRateSamples)
    private val reference16 = ShortArray(halfRateSamples)
    private val out16 = ShortArray(halfRateSamples)
    private val out48 = ShortArray(frameSamples)

    private val micBlock = ShortArray(blockSamples)
    private val referenceBlock = ShortArray(blockSamples)
    private val outBlock = ShortArray(blockSamples)

    // Separate filter state per signal: the microphone and the far end must not share history.
    private val micDownsampler = Rate3Filter()
    private val referenceDownsampler = Rate3Filter()
    private val upsampler = Rate3Filter()

    /** AECM needs the reference at the microphone's own timebase, not ahead of it. */
    override val referenceLeadNanos: Long get() = 0L

    /** Current echo-path delay told to AECM; refined at runtime by [CallEchoTuner]. */
    @Volatile
    var delayMs: Int = initialDelayMs
        private set

    /** Learned echo-path delay; AECM re-aligns its farend buffer over the next frames. */
    fun updateDelayMs(value: Int) {
        val clamped = value.coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)
        if (clamped != delayMs) {
            Log.i(TAG, "webrtc aecm delay $delayMs -> $clamped ms")
            delayMs = clamped
        }
    }

    @Synchronized
    override fun process(frame: ByteArray, reference: ShortArray): Boolean {
        if (handle == 0L) return false
        if (frame.size < frameSamples * 2 || reference.size < frameSamples) return false
        for (i in 0 until frameSamples) {
            mic48[i] = readShort(frame, i)
            reference48[i] = reference[i]
        }
        micDownsampler.decimate(mic48, frameSamples, mic16, halfRateSamples)
        referenceDownsampler.decimate(reference48, frameSamples, reference16, halfRateSamples)
        for (block in 0 until blocks) {
            val offset = block * blockSamples
            mic16.copyInto(micBlock, 0, offset, offset + blockSamples)
            reference16.copyInto(referenceBlock, 0, offset, offset + blockSamples)
            if (nativeBufferFarend(handle, referenceBlock, blockSamples) != 0) return false
            if (nativeProcess(handle, micBlock, outBlock, blockSamples, delayMs) != 0) return false
            outBlock.copyInto(out16, offset, 0, blockSamples)
        }
        upsampler.interpolate(out16, halfRateSamples, out48, frameSamples)
        for (i in 0 until frameSamples) {
            val value = out48[i].toInt()
            frame[i * 2] = value.toByte()
            frame[i * 2 + 1] = (value shr 8).toByte()
        }
        return true
    }

    @Synchronized
    override fun close() {
        val current = handle
        handle = 0L
        if (current != 0L) runCatching { nativeFree(current) }
    }

    private fun readShort(bytes: ByteArray, index: Int): Short {
        val base = index * 2
        return (((bytes[base + 1].toInt() shl 8) or (bytes[base].toInt() and 0xff))).toShort()
    }

    /**
     * Fixed 3:1 rate filter used in both directions of one call.
     *
     * Symmetric windowed-sinc low-pass at 48 kHz: pass-band to ~6.5 kHz, stop-band from ~7.6 kHz,
     * so the 16 kHz image/alias lands above the 8 kHz Nyquist of the AECM stream. Coefficients are
     * computed once per call, never per frame; and the filter keeps [TAPS] input samples between
     * frames so a 20 ms frame boundary is not a discontinuity in the output.
     */
    private class Rate3Filter {
        /** 97 taps at 48 kHz: ~1.6 kHz transition band, stop band above the 16 kHz Nyquist. */
        private val taps = TAPS
        private val coefficients = DoubleArray(taps)
        private val history = ShortArray(taps)

        init {
            val centre = (taps - 1) / 2
            var sum = 0.0
            for (i in 0 until taps) {
                val x = i - centre
                val sinc = if (x == 0) 2.0 * CUTOFF else sin(2.0 * PI * CUTOFF * x) / (PI * x)
                val window = 0.42 - 0.5 * cos(2.0 * PI * i / (taps - 1)) +
                    0.08 * cos(4.0 * PI * i / (taps - 1))
                coefficients[i] = sinc * window
                sum += coefficients[i]
            }
            for (i in 0 until taps) coefficients[i] /= sum
        }

        /** 48 kHz -> 16 kHz. */
        fun decimate(input: ShortArray, inputCount: Int, out: ShortArray, outCount: Int) {
            for (n in 0 until outCount) {
                var acc = 0.0
                val base = n * 3
                for (k in 0 until taps) {
                    val index = base - k
                    val sample = if (index >= 0) {
                        if (index >= inputCount) continue else input[index].toInt()
                    } else {
                        historyAt(index)
                    }
                    acc += coefficients[k] * sample
                }
                out[n] = clamp(acc)
            }
            keepHistory(input, inputCount)
        }

        /** 16 kHz -> 48 kHz. */
        fun interpolate(input: ShortArray, inputCount: Int, out: ShortArray, outCount: Int) {
            for (m in 0 until outCount) {
                var acc = 0.0
                for (k in 0 until taps) {
                    val index = m - k
                    if (index % 3 != 0) continue
                    val sample = if (index >= 0) {
                        val at = index / 3
                        if (at >= inputCount) continue else input[at].toInt()
                    } else {
                        historyAt(index / 3)
                    }
                    acc += coefficients[k] * sample
                }
                out[m] = clamp(acc * 3.0)
            }
            keepHistory(input, inputCount)
        }

        /** [index] is negative: step back from the end of the previous frame's input. */
        private fun historyAt(index: Int): Int {
            val at = taps + index
            return if (at in history.indices) history[at].toInt() else 0
        }

        private fun keepHistory(input: ShortArray, inputCount: Int) {
            for (i in 0 until taps) {
                val index = inputCount - taps + i
                history[i] = if (index >= 0) input[index] else 0
            }
        }

        private fun clamp(value: Double): Short = when {
            value > Short.MAX_VALUE -> Short.MAX_VALUE
            value < Short.MIN_VALUE -> Short.MIN_VALUE
            else -> value.toInt().toShort()
        }

        private companion object {
            const val TAPS = 97
            /** 7 kHz cut-off at 48 kHz, normalised to the sample rate. */
            const val CUTOFF = 7_000.0 / 48_000.0
        }
    }

    companion object {
        private const val TAG = "DiPlay-WebRtcAec"
        const val AECM_RATE = 16_000
        const val MIN_DELAY_MS = 20
        const val MAX_DELAY_MS = 300

        /**
         * Rough echo path delay handed to AECM, in milliseconds, before the runtime tuner has
         * measured the real one. Covers the capture pipeline plus the output chain that the
         * playback head does not include.
         */
        const val DEFAULT_DELAY_MS = 90

        /**
         * Residual echo suppression strength: 4 is the most aggressive mode.
         *
         * The far end hearing its own voice is the failure we are fixing, so suppression wins over
         * the small extra near-end attenuation it applies while the far end speaks.
         */
        private const val ECHO_MODE_AGGRESSIVE = 4
        private const val CNG_ON = 1

        val available: Boolean by lazy {
            runCatching { System.loadLibrary("webrtc_aecm"); true }
                .onFailure { Log.w(TAG, "webrtc aecm library unavailable", it) }
                .getOrDefault(false)
        }

        /** Null when the library is missing, the rate unsupported, or AECM cannot initialise. */
        fun create(frameSamples: Int, sampleRate: Int, delayMs: Int = DEFAULT_DELAY_MS): WebRtcAecm? {
            if (!available || frameSamples <= 0) return null
            if (sampleRate != 48_000) {
                Log.i(TAG, "webrtc aecm skipped: uplink rate ${sampleRate}Hz")
                return null
            }
            if (frameSamples % 3 != 0 || (frameSamples / 3) % (AECM_RATE / 100) != 0) {
                Log.i(TAG, "webrtc aecm skipped: frame $frameSamples is not whole 10 ms units")
                return null
            }
            val handle = runCatching { nativeCreate() }.getOrDefault(0L)
            if (handle == 0L) {
                Log.w(TAG, "webrtc aecm create failed")
                return null
            }
            val init = runCatching { nativeInit(handle, AECM_RATE) }.getOrDefault(-1)
            if (init != 0) {
                Log.w(TAG, "webrtc aecm init failed status=$init")
                runCatching { nativeFree(handle) }
                return null
            }
            runCatching { nativeSetConfig(handle, ECHO_MODE_AGGRESSIVE, CNG_ON) }
            return WebRtcAecm(handle, sampleRate, frameSamples, delayMs)
        }

        @JvmStatic external fun nativeCreate(): Long
        @JvmStatic external fun nativeInit(handle: Long, sampleRate: Int): Int
        @JvmStatic external fun nativeSetConfig(handle: Long, echoMode: Int, cngMode: Int): Int
        @JvmStatic external fun nativeBufferFarend(handle: Long, farend: ShortArray, samples: Int): Int
        @JvmStatic external fun nativeProcess(
            handle: Long,
            near: ShortArray,
            out: ShortArray,
            samples: Int,
            delayMs: Int,
        ): Int
        @JvmStatic external fun nativeFree(handle: Long)
    }
}
