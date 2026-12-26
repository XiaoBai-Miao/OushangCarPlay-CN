package com.shilapi.xcertplay.media

import android.media.AudioFormat as AndroidAudioFormat
import android.content.Context
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import com.shilapi.xcertplay.airplay.MicrophoneCounters
import com.shilapi.xcertplay.airplay.MicrophonePacketizer
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures one PCM microphone stream and sends it back to the phone as sealed CarPlay RTP.
 *
 * The recorder runs only while the matching audio stream is active and is closed on stream
 * teardown. Input-only streams (speech recognition / voice messages) have no downlink RTP, so
 * callers start this at SETUP; telephony may still start after its first downlink packet.
 */
internal class MicrophoneUplink(
    private val config: MicrophoneConfig,
    private val onDiagnostic: (String) -> Unit = {},
    /** CallMicChannel value read when the call starts. */
    private val channelMode: Int = CallMicChannel.AUTO,
    /** The call's far-end audio, when DiPlay's own echo canceller is enabled. */
    private val echoReference: EchoReference? = null,
    /** Only for input-device diagnostics; recording itself needs no Context. */
    private val context: Context? = null,
    /** True = capture through generic AudioSource.MIC, avoiding the car call audio path. */
    private val genericPath: Boolean = false,
) : Closeable {
    private val running = AtomicBoolean(false)
    private val stats = MicrophoneCaptureStats(config, report = { message ->
        Log.i(TAG, message)
        onDiagnostic(message)
    })
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var opusEncoder: OpusEncoder? = null
    @Volatile private var effects: List<AudioEffect> = emptyList()
    @Volatile private var echoCanceller: CallEchoCanceller? = null
    private var echoFrame: ShortArray? = null
    /** Measures the real echo delay and reports AEC quality; only for the software canceller. */
    private var echoTuner: CallEchoTuner? = null
    @Volatile private var captureChannels = config.channels
    @Volatile private var selectedMicChannel = CallMicChannel.AUTO
    private var thread: Thread? = null

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true

        val requestedChannel = if (config.audioType == "telephony") {
            CallMicChannel.sanitize(channelMode)
        } else {
            CallMicChannel.AUTO
        }
        // A call is negotiated as mono. Selecting one array channel therefore captures
        // stereo from the HAL and folds the chosen channel down to the mono frame the
        // iPhone expects; AUTO keeps the previous mono capture untouched.
        var captureChannels = if (requestedChannel != CallMicChannel.AUTO && config.channels == 1) 2 else config.channels
        var channelMask = if (captureChannels >= 2) {
            AndroidAudioFormat.CHANNEL_IN_STEREO
        } else {
            AndroidAudioFormat.CHANNEL_IN_MONO
        }
        var minBuffer = AudioRecord.getMinBufferSize(
            config.sampleRate,
            channelMask,
            AndroidAudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            Log.w(TAG, "microphone unavailable rate=${config.sampleRate} channels=${config.channels}")
            stats.failure(MicrophoneFailureStage.MIN_BUFFER, code = minBuffer)
            running.set(false)
            return false
        }

        val source = if (genericPath) MediaRecorder.AudioSource.MIC else when (config.audioType) {
            "telephony" -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            // Voice-recognition uplinks must NOT use VOICE_RECOGNITION on this head unit.
            //
            // Measured 2026-10-21 18:55 on the car (release build): VOICE_RECOGNITION delivered
            // 367 KB/s against a 96 KB/s baseline, i.e. ~3.8x the negotiated rate. The wall-clock
            // pacing below then decimates 3.8:1 with no low-pass filter, which does not produce
            // "a few dropped frames" but a pitch-shifted, aliased clip - the "WeChat voice is all
            // noise" report. Pacing fixes the packet rate, not the waveform.
            //
            // VOICE_COMMUNICATION delivered the correct 95 KB/s in the 2026-10-20 21:56 log, so
            // pacing becomes a safety net instead of the primary mechanism. The known drawback is
            // that it moves the head unit onto its call audio path; the volume guard in
            // AndroidMediaSink (music-level snapshot and restore around a call) covers that, and
            // the guidance-volume key routing is decided by navigationAudioActive(), which this
            // source choice does not touch.
            "speechrecognition" -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            else -> MediaRecorder.AudioSource.MIC
        }
        val nextEncoder = if (config.codec == AudioCodecKind.OPUS) {
            OpusEncoder(config.bitrate ?: 48_000, config.sampleRate).takeIf { it.available }
        } else {
            null
        }
        if (config.codec == AudioCodecKind.OPUS && nextEncoder == null) {
            Log.w(TAG, "microphone Opus encoder is unavailable")
            stats.failure(MicrophoneFailureStage.ENCODER)
            running.set(false)
            return false
        }
        fun buildRecorder(mask: Int, channels: Int): AudioRecord? {
            val bytes = config.frameBytes * channels / config.channels.coerceAtLeast(1)
            val size = maxOf(minBuffer * 2, bytes * 4)
            return runCatching {
                AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(
                        AndroidAudioFormat.Builder()
                            .setEncoding(AndroidAudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(config.sampleRate)
                            .setChannelMask(mask)
                            .build(),
                    )
                    .setBufferSizeInBytes(size)
                    .build()
                    .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            }.getOrElse { error ->
                Log.w(TAG, "microphone recorder creation failed mask=$mask channels=$channels", error)
                null
            }
        }
        var nextRecorder = buildRecorder(channelMask, captureChannels)
        if (nextRecorder == null && captureChannels == 2 && config.channels == 1) {
            // Some vendor HALs expose only mono while negotiating a call. Fall back to the
            // normal mono path rather than failing the call; AUTO is what actually runs.
            Log.i(TAG, "microphone stereo capture unavailable; falling back to mono")
            captureChannels = 1
            channelMask = AndroidAudioFormat.CHANNEL_IN_MONO
            minBuffer = AudioRecord.getMinBufferSize(
                config.sampleRate,
                channelMask,
                AndroidAudioFormat.ENCODING_PCM_16BIT,
            )
            nextRecorder = buildRecorder(channelMask, 1)
        }
        if (nextRecorder == null) {
            stats.failure(MicrophoneFailureStage.RECORDER_CREATION)
            nextEncoder?.close()
            running.set(false)
            return false
        }

        val nextSocket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("::"), 0))
            }
        } catch (error: Exception) {
            Log.e(TAG, "microphone socket creation failed", error)
            stats.failure(MicrophoneFailureStage.SOCKET_CREATION, error)
            nextRecorder.release()
            nextEncoder?.close()
            running.set(false)
            return false
        }

        recorder = nextRecorder
        socket = nextSocket
        opusEncoder = nextEncoder
        this.captureChannels = captureChannels
        this.selectedMicChannel = if (captureChannels == 2) requestedChannel else CallMicChannel.AUTO
        return try {
            logInputDiagnostics(nextRecorder)
            if (config.audioType == "telephony") {
                createEchoCanceller()
                effects = voiceEffects(nextRecorder.audioSessionId)
            }
            nextRecorder.startRecording()
            stats.started(routeType(nextRecorder))
            // The rate the device actually runs at, next to the one we negotiated. When these
            // differ the uplink is unusable no matter how well the pacing hides it, and this line
            // is the quickest way to see that from a field report.
            val channelLine = "Microphone: source=$source requestedRate=${config.sampleRate} " +
                "actualRate=${nextRecorder.sampleRate} outputChannels=${config.channels} " +
                "captureChannels=$captureChannels channelMode=${this.selectedMicChannel}"
            Log.i(TAG, channelLine)
            onDiagnostic(channelLine)
            thread = Thread({ capture(nextRecorder, nextSocket) }, "carplay-mic").apply {
                isDaemon = true
                start()
            }
            true
        } catch (error: Exception) {
            Log.e(TAG, "microphone recording failed", error)
            stats.failure(MicrophoneFailureStage.RECORDING, error)
            release()
            false
        }
    }

    /** Creates DiPlay's own canceller when the setting is on and the reference is there. */
    private fun createEchoCanceller() {
        if (echoReference == null) {
            onDiagnostic("Microphone: echo canceller off (no reference); platform AEC/NS only")
            return
        }
        if (config.channels != 1) {
            onDiagnostic("Microphone: echo canceller skipped (channels=${config.channels})")
            return
        }
        val frameSamples = config.frameBytes / 2
        // WebRTC AECM first: this is the canceller the working reference app on this head unit
        // runs. Speex stays as the fallback for a build without the native library.
        val aecm = WebRtcAecm.create(frameSamples, config.sampleRate)
        if (aecm != null) {
            echoCanceller = aecm
            echoFrame = ShortArray(aecm.frameSamples)
            if (context != null) {
                echoTuner = CallEchoTuner(context, config.sampleRate, aecm.frameSamples, aecm, onDiagnostic)
            }
            onDiagnostic(
                "Microphone: echo canceller=webrtc-aecm frame=${aecm.frameSamples} " +
                    "rate=${config.sampleRate} delay=${aecm.delayMs}ms",
            )
            return
        }
        val speex = SpeexEchoCanceller.create(
            frameSamples = frameSamples,
            sampleRate = config.sampleRate,
            tailMillis = ECHO_TAIL_MILLIS,
        )
        if (speex == null) {
            onDiagnostic("Microphone: echo canceller unavailable; platform AEC/NS only")
            return
        }
        echoCanceller = speex
        echoFrame = ShortArray(speex.frameSamples)
        onDiagnostic(
            "Microphone: echo canceller=speex frame=${speex.frameSamples} " +
                "tail=${ECHO_TAIL_MILLIS}ms rate=${config.sampleRate}",
        )
    }

    /**
     * Platform AEC/NS, or their controllers while the software canceller runs.
     *
     * VOICE_COMMUNICATION can enable AEC by itself. Running a second canceller on top of a working
     * platform one stacks two cancellers and made the far end hear the echo more prominently (field
     * report 2026-11-26), so the platform controller is created explicitly disabled while the
     * software one runs. If it cannot be disabled the software canceller is dropped instead; if it
     * cannot be created at all, no platform canceller can be running in this session and the
     * software one stands alone.
     */
    private fun voiceEffects(sessionId: Int): List<AudioEffect> {
        var aec: AudioEffect? = null
        if (echoCanceller != null) {
            val controller = runCatching {
                if (AcousticEchoCanceler.isAvailable()) {
                    AcousticEchoCanceler.create(sessionId)
                } else {
                    null
                }
            }.getOrNull()
            if (controller == null) {
                onDiagnostic("Microphone: platform AEC unavailable; software AEC handles echo")
            } else {
                val status = runCatching { controller.setEnabled(false) }.getOrDefault(-1)
                if (status == AudioEffect.SUCCESS && !controller.enabled) {
                    onDiagnostic("Microphone: effect=AEC enabled=false (software AEC owns echo)")
                    aec = controller
                } else {
                    onDiagnostic(
                        "Microphone: effect=AEC could not be disabled status=$status; " +
                            "dropping software AEC",
                    )
                    runCatching { controller.release() }
                    echoCanceller?.close()
                    echoCanceller = null
                    echoFrame = null
                }
            }
        }
        if (echoCanceller == null) {
            aec = enabledEffect("AEC") {
                if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sessionId) else null
            }
        }
        // Noise suppression before the canceller distorts the echo it has to model; the software
        // cancellers denoise after cancelling instead.
        val ns = if (echoCanceller != null) {
            configuredEffect("NS", false) {
                if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sessionId) else null
            }
        } else {
            enabledEffect("NS") {
                if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sessionId) else null
            }
        }
        return listOfNotNull(aec, ns)
    }

    // Advertised effects may still fail to initialize on a vendor ROM. Keep recording without them.
    private fun enabledEffect(name: String, create: () -> AudioEffect?): AudioEffect? =
        configuredEffect(name, true, create)

    private fun configuredEffect(
        name: String,
        enabled: Boolean,
        create: () -> AudioEffect?,
    ): AudioEffect? {
        var effect: AudioEffect? = null
        try {
            effect = create()
            if (effect != null) {
                val status = effect.setEnabled(enabled)
                if (status == AudioEffect.SUCCESS && effect.enabled == enabled) {
                    onDiagnostic("Microphone: effect=$name enabled=$enabled")
                    return effect
                }
                onDiagnostic("Microphone: effect=$name could not be set enabled=$enabled status=$status")
            } else {
                onDiagnostic("Microphone: effect=$name unavailable")
            }
        } catch (error: RuntimeException) {
            onDiagnostic("Microphone: effect=$name unavailable ${error.javaClass.simpleName}")
        }
        effect?.let(::releaseEffect)
        return null
    }

    /**
     * The UNI-V has a four-mic array managed by the vendor voice engine. A third-party
     * AudioRecord can end up on a different raw mix, so log exactly which input Android
     * exposes, which one this recorder routed to, and how many channels the device reports.
     */
    private fun logInputDiagnostics(recorder: AudioRecord) {
        val manager = runCatching { context?.getSystemService(AudioManager::class.java) }.getOrNull()
        val inputs = runCatching {
            manager?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.joinToString(";") { device ->
                "type=${device.type} id=${device.id} name=${device.productName} " +
                    "ch=${device.channelCounts.joinToString("/")} " +
                    "rates=${device.sampleRates.joinToString("/")}"
            }
        }.getOrNull()
        val routed = runCatching {
            recorder.routedDevice?.let { device ->
                "type=${device.type} id=${device.id} name=${device.productName} " +
                    "addr=${device.address} ch=${device.channelCounts.joinToString("/")}"
            }
        }.getOrNull()
        onDiagnostic(
            "Microphone: inputs=[${inputs ?: "unavailable"}] routed=[${routed ?: "none"}] " +
                "channelCount=${recorder.channelCount} rate=${recorder.sampleRate} " +
                "AEC+available=${AcousticEchoCanceler.isAvailable()} " +
                "NS+available=${NoiseSuppressor.isAvailable()}",
        )
    }

    private fun releaseEffect(effect: AudioEffect) {
        try {
            effect.release()
        } catch (error: RuntimeException) {
            Log.w(TAG, "microphone effect release failed", error)
        }
    }

    private fun capture(recorder: AudioRecord, socket: DatagramSocket) {
        val frame = ByteArray(config.frameBytes)
        val channels = captureChannels
        val selected = selectedMicChannel
        val rawFrame = ByteArray(frame.size * channels / config.channels.coerceAtLeast(1))
        val readBuffer = ByteArray(maxOf(rawFrame.size, MIN_READ_BYTES))
        val counters = MicrophoneCounters()
        val routeInfo = { routeType(recorder) }
        // Wall-clock pacing. A capture device that returns faster than the negotiated rate would
        // otherwise make the phone play the microphone at that speed - the "it is all noise"
        // voice clip. Frames that arrive ahead of their slot are dropped instead of sent, so the
        // RTP timeline always matches real time whatever the device does.
        val frameNanos = config.samplesPerPacket.toLong() * 1_000_000_000L / config.sampleRate
        val clockBase = System.nanoTime()
        var framesPaced = 0L
        // Every assembled frame advances the capture timeline, including frames the pacing drops:
        // the echo reference is looked up at this frame's own capture time, and doing that with a
        // wall clock read at processing time made the reference jump by up to one read chunk
        // (about 20 ms) from frame to frame - far too much jitter for an echo canceller, whose
        // whole job is sample-accurate alignment.
        var framesAssembled = 0L
        var filled = 0
        try {
            while (running.get()) {
                stats.reading()
                val count = recorder.read(readBuffer, 0, readBuffer.size, AudioRecord.READ_BLOCKING)
                stats.read(count)
                if (count < 0) {
                    if (running.get()) {
                        Log.e(TAG, "microphone read failed code=$count")
                        stats.failure(MicrophoneFailureStage.READ, code = count)
                    }
                    return
                }
                if (count == 0) {
                    stats.flush(routeType = routeInfo)
                    continue
                }
                var offset = 0
                while (offset < count && running.get()) {
                    val copied = minOf(rawFrame.size - filled, count - offset)
                    readBuffer.copyInto(rawFrame, filled, offset, offset + copied)
                    filled += copied
                    offset += copied
                    if (filled == rawFrame.size) {
                        if (channels == 2 && config.channels == 1) {
                            selectChannel(rawFrame, frame, selected)
                        } else {
                            rawFrame.copyInto(frame, 0, 0, frame.size)
                        }
                        val due = clockBase + (framesPaced + 1) * frameNanos
                        val frameEndNs = clockBase + (framesAssembled + 1) * frameNanos
                        framesAssembled++
                        if (System.nanoTime() + frameNanos / 2 >= due) {
                            processEcho(recorder, frame, frameEndNs)
                            sendFrame(socket, counters, frame)
                            framesPaced++
                        } else {
                            stats.pacedDrop()
                        }
                        filled = 0
                    }
                }
                stats.flush(routeType = routeInfo)
            }
        } catch (error: Exception) {
            if (running.get()) {
                Log.e(TAG, "microphone capture failed", error)
                stats.failure(MicrophoneFailureStage.CAPTURE, error)
            }
        } finally {
            stats.flush(ended = true, routeType = routeInfo)
            running.set(false)
            release()
        }
    }


    /**
     * Runs DiPlay's canceller on one captured frame; leaves the frame untouched otherwise.
     *
     * [frameEndNs] is this frame's capture time on the capture clock, not the time processing
     * happens: the reference has to be looked up at the sample's own moment.
     */
    private fun processEcho(recorder: AudioRecord, frame: ByteArray, frameEndNs: Long) {
        val canceller = echoCanceller ?: return
        val reference = echoReference ?: return
        val samples = echoFrame ?: return
        if (!reference.read(samples, frameEndNs + canceller.referenceLeadNanos)) return
        echoTuner?.beforeProcess(recorder, frame, samples)
        runCatching { canceller.process(frame, samples) }.onFailure { error ->
            // A native failure must not silence the call: fall back to the raw capture.
            Log.w(TAG, "microphone echo canceller failed", error)
            echoCanceller = null
        }
        echoTuner?.afterProcess(frame)
    }

    /** Stereo 16-bit capture -> the one mono 16-bit channel the iPhone negotiated. */
    private fun selectChannel(stereo: ByteArray, mono: ByteArray, mode: Int) {
        val samples = mono.size / 2
        for (i in 0 until samples) {
            val base = i * 4
            val left = (stereo[base].toInt() and 0xff) or (stereo[base + 1].toInt() shl 8)
            val right = (stereo[base + 2].toInt() and 0xff) or (stereo[base + 3].toInt() shl 8)
            val value = when (mode) {
                CallMicChannel.LEFT -> left
                CallMicChannel.RIGHT -> right
                CallMicChannel.MIX -> (left + right) / 2
                else -> left
            }
            mono[i * 2] = value.toByte()
            mono[i * 2 + 1] = (value shr 8).toByte()
        }
    }

    private fun sendFrame(socket: DatagramSocket, counters: MicrophoneCounters, frame: ByteArray) {
        val bodies = if (config.codec == AudioCodecKind.OPUS) {
            opusEncoder?.encode(frame).orEmpty()
        } else {
            listOf(MicrophonePacketizer.toWirePcm(frame))
        }
        stats.encoded(bodies.size, if (bodies.isEmpty()) 1 else bodies.count { it.isEmpty() })
        bodies.forEach { body ->
            sendPacket(
                socket = socket,
                counters = counters,
                body = body,
                samples = config.samplesPerPacket,
            )
        }
    }

    private fun sendPacket(
        socket: DatagramSocket,
        counters: MicrophoneCounters,
        body: ByteArray,
        samples: Int,
    ) {
        val packet = MicrophonePacketizer.sealPacket(
            key = config.key,
            payloadType = config.payloadType,
            counters = counters,
            body = body,
            samples = samples,
        )
        try {
            socket.send(DatagramPacket(packet, packet.size, config.host, config.port))
            stats.sent()
        } catch (error: Exception) {
            stats.sendFailed()
            if (running.get()) throw error
        }
    }

    private fun routeType(recorder: AudioRecord): Int? = runCatching { recorder.routedDevice?.type }.getOrNull()

    override fun close() {
        if (!running.compareAndSet(true, false)) {
            release()
            return
        }
        try {
            recorder?.stop()
        } catch (_: Exception) {
            // Best effort; release below is authoritative.
        }
        try {
            socket?.close()
        } catch (_: Exception) {
            // Best effort.
        }
        thread?.let { worker ->
            try {
                worker.join(CLOSE_JOIN_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (worker.isAlive) worker.interrupt()
        }
        release()
    }

    @Synchronized
    private fun release() {
        running.set(false)
        val currentEffects = effects
        effects = emptyList()
        currentEffects.forEach(::releaseEffect)
        val currentRecorder = recorder
        recorder = null
        try {
            currentRecorder?.release()
        } catch (_: Exception) {
            // Best effort.
        }
        val currentSocket = socket
        socket = null
        try {
            currentSocket?.close()
        } catch (_: Exception) {
            // Best effort.
        }
        val currentEncoder = opusEncoder
        opusEncoder = null
        currentEncoder?.close()
        val currentTuner = echoTuner
        echoTuner = null
        runCatching { currentTuner?.close() }
        val currentCanceller = echoCanceller
        echoCanceller = null
        echoFrame = null
        runCatching { currentCanceller?.close() }
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val MIN_READ_BYTES = 2_048
        const val CLOSE_JOIN_MILLIS = 500L
        /** Speex adaptive filter tail, used only when WebRTC AECM is unavailable. */
        const val ECHO_TAIL_MILLIS = 250
    }
}
