package com.shilapi.xcertplay.media

import android.content.Context
import android.media.AudioRecord
import android.util.Log
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import kotlin.math.sqrt

/**
 * Runtime tuning for the software call echo canceller.
 *
 * AECM must be told how far the echo trails the far-end reference. The reference here comes from
 * the sink's speaker-clock ring, so the remaining unknown is only the capture pipeline's own
 * latency - but a wrong value is why the first seconds of a call still echo: AECM needs time to
 * find the real delay by itself. This class measures that delay directly.
 *
 * While the far end speaks, the microphone envelope is the reference envelope shifted by the echo
 * path. The two 20 ms envelopes are cross-correlated over 0..300 ms; a strong, distinct peak gives
 * the delay, which is then handed to AECM. Until the delay is resolved (or the first 1.5 s are
 * over) the uplink is held a bit down whenever the far end is talking, so the far end does not hear
 * the not-yet-cancelled onset echo.
 *
 * It also reports RMS levels once a second - input, output and far end - which is the only way to
 * see from a field log that the canceller is actually working, and dumps raw PCM when the
 * `call-pcm.enabled` marker file exists in the app's files directory.
 */
internal class CallEchoTuner(
    private val context: Context?,
    private val rate: Int,
    private val frameSamples: Int,
    private val canceller: WebRtcAecm,
    private val report: (String) -> Unit,
) : Closeable {
    private val frameMillis = frameSamples * 1000 / rate
    private val maxLagFrames = (MAX_DELAY_MS / frameMillis).coerceAtLeast(1)
    private val envLength = (ENV_MILLIS / frameMillis).coerceAtLeast(8)
    private val micEnv = DoubleArray(envLength)
    private val refEnv = DoubleArray(envLength)
    private var envIndex = 0
    private var envCount = 0

    private var frames = 0L
    private var delayResolved = false
    private var delayAttempts = 0
    private var reportedDelayMs = -1
    private var appliedGain = 1.0f

    private var statsMic = 0.0
    private var statsOut = 0.0
    private var statsRef = 0.0
    private var statsFrames = 0

    private var dumpMic: FileOutputStream? = null
    private var dumpRef: FileOutputStream? = null
    private var dumpFrames = 0L
    private val dumpEnabled: Boolean by lazy {
        val dir = context?.filesDir ?: return@lazy false
        File(dir, DUMP_MARKER).isFile
    }

    /** Echo return below this reference level is silence: no correlation is possible there. */
    private val refActiveRms = 600.0

    /** Slow average of the far-end level, for detecting the start of a far-end phrase. */
    private var refSlow = 0.0
    /** Number of frames left to hold the burst-onset mask. */
    private var onsetHoldFrames = 0
    private var onsetEvents = 0

    /** Microphone input level of one frame, before the canceller runs. */
    fun beforeProcess(recorder: AudioRecord, frame: ByteArray, reference: ShortArray) {
        frames++
        val micRms = pcmRms(frame, frameSamples)
        val refRms = shortRms(reference, frameSamples)
        micEnv[envIndex] = micRms
        refEnv[envIndex] = refRms
        envIndex = (envIndex + 1) % envLength
        if (envCount < envLength) envCount++
        statsMic += micRms * micRms
        statsRef += refRms * refRms
        writeDump(frame, reference)

        // Track the far-end level to catch the start of each phrase. An echo canceller always
        // leaks during the first frames of a new phrase - its residual suppressor has not seen the
        // new far-end energy yet - and that is exactly the "first two syllables echo" the driver
        // hears. A short, near-end-aware mask over those frames covers it.
        refSlow = refSlow * (1.0 - REF_SLOW_WEIGHT) + refRms * REF_SLOW_WEIGHT
        if (refSlow > 200.0 && refRms > refSlow * ONSET_RATIO && refRms > ONSET_ABS_RMS) {
            onsetHoldFrames = ONSET_HOLD_FRAMES
            onsetEvents++
        }

        // Measure once enough far-end speech has gone through, then keep re-checking a few times
        // in case the first attempt landed on silence.
        if (!delayResolved && envCount >= minOf(envLength, 40) &&
            frames % (if (delayAttempts == 0) 5 else 25) == 0L &&
            delayAttempts < MAX_DELAY_ATTEMPTS
        ) {
            delayAttempts++
            estimateDelay(recorder)
        }
    }

    /** Microphone level after the canceller, and the onset mask. */
    fun afterProcess(frame: ByteArray) {
        val outRms = pcmRms(frame, frameSamples)
        statsOut += outRms * outRms
        statsFrames++
        applyOnsetMask(frame, outRms)
        if (statsFrames >= STATS_FRAMES) {
            val n = statsFrames.toDouble()
            val line = "Microphone: aec frames=$frames mic=${db(sqrt(statsMic / n))} " +
                "out=${db(sqrt(statsOut / n))} ref=${db(sqrt(statsRef / n))} " +
                "delay=${reportedDelayMs}ms learned=$delayResolved mask=$appliedGain " +
                "onsets=$onsetEvents"
            Log.i(TAG, line)
            report(line)
            statsMic = 0.0
            statsOut = 0.0
            statsRef = 0.0
            statsFrames = 0
        }
    }

    private fun estimateDelay(recorder: AudioRecord) {
        // Mean-removed normalised cross-correlation of the two envelopes.
        val meanMic = mean(micEnv, envCount)
        val meanRef = mean(refEnv, envCount)
        var bestLag = -1
        var best = -2.0
        var second = -2.0
        for (lag in 0..minOf(maxLagFrames, envCount / 2)) {
            var numerator = 0.0
            var denomMic = 0.0
            var denomRef = 0.0
            // Oldest-to-newest order; index 0 of each series is the oldest sample.
            for (i in lag until envCount) {
                val m = micEnv[indexOf(i)] - meanMic
                val r = refEnv[indexOf(i - lag)] - meanRef
                numerator += m * r
                denomMic += m * m
                denomRef += r * r
            }
            val denom = sqrt(denomMic * denomRef)
            val correlation = if (denom > 0.0) numerator / denom else 0.0
            if (correlation > best) {
                second = best
                best = correlation
                bestLag = lag
            } else if (correlation > second) {
                second = correlation
            }
        }
        val measured = inputLatencyMs(recorder)
        val line = "Microphone: aec delay estimate lag=${bestLag * frameMillis}ms " +
            "corr=${"%.2f".format(best)} second=${"%.2f".format(second)} " +
            "inputLatency=${measured ?: -1}ms"
        Log.i(TAG, line)
        report(line)
        if (bestLag >= 0 && best >= MIN_CORRELATION && best - second >= MIN_PEAK_MARGIN) {
            // The envelope pair for frame n covers a window; centre the estimate inside it.
            val delay = (bestLag * frameMillis + frameMillis / 2).coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)
            resolveDelay(delay, "correlation lag (input latency ${measured ?: -1}ms)")
            return
        }
        // No clear speech structure to correlate (or a silent call). The recorder's own timestamp
        // still gives the capture latency from the same timebase as the reference, so fall back to
        // it - plus the amplifier side of the output chain that the playback head does not include.
        if (measured != null && delayAttempts >= 2) {
            val delay = (measured + OUTPUT_CHAIN_MARGIN_MS).coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)
            resolveDelay(delay, "recorder timestamp ${measured}ms + $OUTPUT_CHAIN_MARGIN_MS ms")
        }
    }

    private fun resolveDelay(delay: Int, source: String) {
        reportedDelayMs = delay
        delayResolved = true
        canceller.updateDelayMs(delay)
        report("Microphone: aec delay set ${delay}ms ($source)")
    }

    /** Maps a monotonically increasing series index to the ring slot. */
    private fun indexOf(seriesIndex: Int): Int {
        val start = (envIndex - envCount + seriesIndex) % envLength
        return if (start < 0) start + envLength else start
    }

    private fun mean(values: DoubleArray, count: Int): Double {
        var sum = 0.0
        for (i in 0 until count) sum += values[indexOf(i)]
        return if (count > 0) sum / count else 0.0
    }

    private fun applyOnsetMask(frame: ByteArray, outRms: Double) {
        var target = 1.0f
        // Phase 1: before the delay is known AECM has not aligned yet. Hold the uplink down while
        // the far end is talking, so the far end hears no not-yet-cancelled onset echo.
        if (!delayResolved) {
            val refNow = refEnv[indexOf(envCount - 1)]
            if (refNow > refActiveRms) {
                val progress = (frames.toDouble() / MASK_FRAMES).coerceIn(0.0, 1.0)
                target = (MASK_MIN_GAIN + (1.0 - MASK_MIN_GAIN) * progress).toFloat()
            }
        }
        // Phase 2: a new far-end phrase always leaks for its first few frames. Hold briefly while
        // the near end is quiet; if the driver is also speaking, their first word would be cut, so
        // the burst mask steps aside and the canceller's own double-talk handling applies.
        if (onsetHoldFrames > 0) {
            val refNow = refEnv[indexOf(envCount - 1)]
            if (outRms < NEAR_ACTIVE_RMS && refNow > refActiveRms) {
                target = minOf(target, ONSET_GAIN)
                onsetHoldFrames--
            } else {
                onsetHoldFrames = 0
            }
        }
        // Fast attack, slower release: the leak starts at the first frame of the phrase.
        val gain = if (target < appliedGain) {
            target
        } else {
            (appliedGain + RELEASE_STEP).coerceAtMost(target)
        }
        if (gain >= 1.0f && appliedGain >= 1.0f) {
            appliedGain = 1.0f
            return
        }
        for (i in 0 until frameSamples) {
            val base = i * 2
            val value = ((frame[base + 1].toInt() shl 8) or (frame[base].toInt() and 0xff))
            val scaled = (value * gain).toInt().coerceIn(-32768, 32767)
            frame[base] = scaled.toByte()
            frame[base + 1] = (scaled shr 8).toByte()
        }
        appliedGain = gain
    }

    /**
     * AudioRecord's own timestamp: the frame just read was captured this long ago.
     *
     * Not every vendor HAL fills this in; a value outside a sane range is ignored.
     */
    private fun inputLatencyMs(recorder: AudioRecord): Int? {
        if (android.os.Build.VERSION.SDK_INT < 24) return null
        val timestamp = android.media.AudioTimestamp()
        // Modern SDKs return a status code here (older ones returned a boolean).
        val status = runCatching {
            recorder.getTimestamp(timestamp, android.media.AudioTimestamp.TIMEBASE_MONOTONIC)
        }.getOrDefault(-1)
        if (status != android.media.AudioRecord.SUCCESS) return null
        val capturedNs = timestamp.nanoTime
        if (capturedNs <= 0L) return null
        val latencyMs = (System.nanoTime() - capturedNs) / 1_000_000L
        if (latencyMs < -100L || latencyMs > 500L) return null
        return latencyMs.toInt()
    }

    private fun writeDump(frame: ByteArray, reference: ShortArray) {
        if (!dumpEnabled || dumpFrames >= DUMP_FRAMES) return
        try {
            val dir = context?.filesDir ?: return
            val base = File(dir, DUMP_DIRECTORY).apply { mkdirs() }
            if (dumpMic == null) {
                val stamp = System.currentTimeMillis()
                dumpMic = FileOutputStream(File(base, "mic-$stamp.pcm"), false)
                dumpRef = FileOutputStream(File(base, "ref-$stamp.pcm"), false)
                report("Microphone: pcm dump ${base.absolutePath} (mic-$stamp.pcm, ref-$stamp.pcm)")
            }
            dumpMic?.write(frame)
            val refBytes = ByteArray(frameSamples * 2)
            for (i in 0 until frameSamples) {
                val value = reference[i].toInt()
                refBytes[i * 2] = value.toByte()
                refBytes[i * 2 + 1] = (value shr 8).toByte()
            }
            dumpRef?.write(refBytes)
            dumpFrames++
            if (dumpFrames >= DUMP_FRAMES) closeDumps()
        } catch (error: Exception) {
            Log.w(TAG, "call pcm dump failed", error)
            closeDumps()
        }
    }

    private fun closeDumps() {
        runCatching { dumpMic?.close() }
        runCatching { dumpRef?.close() }
        dumpMic = null
        dumpRef = null
        if (dumpFrames > 0) report("Microphone: pcm dump closed after $dumpFrames frames")
    }

    override fun close() {
        closeDumps()
        report(
            "Microphone: aec summary frames=$frames delay=${reportedDelayMs}ms " +
                "learned=$delayResolved attempts=$delayAttempts",
        )
    }

    private fun pcmRms(bytes: ByteArray, samples: Int): Double {
        var sum = 0.0
        for (i in 0 until samples) {
            val base = i * 2
            if (base + 1 >= bytes.size) break
            val value = ((bytes[base + 1].toInt() shl 8) or (bytes[base].toInt() and 0xff))
            sum += (value * value).toDouble()
        }
        return if (samples > 0) sqrt(sum / samples) else 0.0
    }

    private fun shortRms(values: ShortArray, samples: Int): Double {
        var sum = 0.0
        for (i in 0 until samples.coerceAtMost(values.size)) {
            val value = values[i].toInt()
            sum += (value * value).toDouble()
        }
        return if (samples > 0) sqrt(sum / samples) else 0.0
    }

    private fun db(rms: Double): String {
        if (rms <= 0.0) return "-inf"
        val value = 20.0 * kotlin.math.log10(rms / 32768.0)
        return "%.1f".format(value)
    }

    private companion object {
        const val TAG = "DiPlay-EchoTuner"
        const val ENV_MILLIS = 1_280
        const val MAX_DELAY_MS = 300
        const val MIN_DELAY_MS = 20
        /** Amplifier/HAL output latency between the playback head and real sound. */
        const val OUTPUT_CHAIN_MARGIN_MS = 30
        const val MIN_CORRELATION = 0.55
        const val MIN_PEAK_MARGIN = 0.04
        const val MAX_DELAY_ATTEMPTS = 8
        /** 1.5 s of masking at most; the delay is normally learned well before that. */
        const val MASK_FRAMES = 75.0
        const val MASK_MIN_GAIN = 0.30f

        /** Far-end phrase onset: level jumps this many times above its slow average. */
        const val ONSET_RATIO = 2.2
        const val ONSET_ABS_RMS = 400.0
        const val REF_SLOW_WEIGHT = 0.02
        /** 160 ms of burst-onset mask; longer starts to eat the driver's own first word. */
        const val ONSET_HOLD_FRAMES = 8
        const val ONSET_GAIN = 0.25f
        /** Post-canceller level that counts as the driver speaking (near-end active). */
        const val NEAR_ACTIVE_RMS = 600.0
        const val RELEASE_STEP = 0.12f
        const val STATS_FRAMES = 50
        const val DUMP_FRAMES = 750L
        const val DUMP_MARKER = "call-pcm.enabled"
        const val DUMP_DIRECTORY = "call-pcm"
    }
}
