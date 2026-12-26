package com.shilapi.xcertplay.media

import android.content.Context
import android.graphics.ImageFormat
import android.media.AudioAttributes
import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.PlaybackParams
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioStreamId
import com.shilapi.xcertplay.airplay.BufferedAudioStream
import com.shilapi.xcertplay.airplay.MediaSink
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import com.shilapi.xcertplay.airplay.VideoCodec
import com.shilapi.xcertplay.airplay.toHexString
import com.shilapi.xcertplay.compat.AudioFocusRequestCompat
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

/** Decoded screen picture: full coded buffer plus the crop rectangle the phone reports. */
data class ScreenStreamGeometry(
    val streamWidth: Int,
    val streamHeight: Int,
    val cropLeft: Int,
    val cropTop: Int,
    val cropWidth: Int,
    val cropHeight: Int,
)

/** AudioTrack's attributes getter is only available from Android 10. */
internal fun audioTrackAttributesForFocus(track: AudioTrack, configured: AudioAttributes): AudioAttributes =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) track.audioAttributes else configured

internal class AudioFocusCoordinator(
    context: Context?,
    private val enabled: Boolean,
    // Read per duck so the slider takes effect on the next prompt, not the next connection.
    private val duckPercent: () -> Int = { DEFAULT_DUCK_PERCENT },
    private val report: (String) -> Unit = {},
) {
    private data class Entry(val channel: AudioChannel, val attributes: AudioAttributes)

    private val manager = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val active = LinkedHashMap<AudioTrack, Entry>()
    private var request: AudioFocusRequestCompat? = null
    private var requestedChannel: AudioChannel? = null
    // Volume applied to every active track, so a duck is never stacked on a duck: the head unit's
    // own policy re-evaluates focus every few seconds during a call and would otherwise pull the
    // media level down once per evaluation (field report: "media volume drops a notch every few
    // seconds while on a call").
    private var appliedVolume = FULL_VOLUME
    private val volumeHandler = Handler(Looper.getMainLooper())
    /** Music level while ducked; 100 % = the original level (no ducking), 10 % ≈ -24 dB. */
    private fun duckVolume(): Float {
        val percent = duckPercent().coerceIn(DUCK_PERCENT_MIN, DUCK_PERCENT_MAX)
        // Perceived-loudness linear: every percent step is the same number of dB. 100% = 0 dB,
        // 10% = -DUCK_MAX_ATTENUATION_DB. The ceiling is 100%: boosting past it was tried to
        // offset a head unit that ducks on its own and measured useless on the car (its level
        // clamp eats the boost and the boosted track clipped), see 2026-11-29.
        val db = -DUCK_MAX_ATTENUATION_DB * (100 - percent) / (100 - DUCK_PERCENT_MIN).toDouble()
        return Math.pow(10.0, db / 20.0).toFloat().coerceIn(0.01f, 1f)
    }
    /** A duck request with an expiry: the head unit's CAN_DUCK or the phone's duckAudio. */
    private var timedDucking = false
    /** Set for as long as a navigation prompt is playing; we observe this exactly. */
    private var guidanceDucking = false
    // Our own duck is only ever meant to bridge a short prompt, so it undoes itself. The head unit
    // does not always send AUDIOFOCUS_GAIN when the interrupting audio ends, and without this the
    // music stayed at 20 % for the rest of the drive - field report: "it turned the media volume
    // down once and never brought it back". The phone's own duck/unduck commands measure 9-10 s in
    // the field, so 12 s sits just past them and only fires when the restore really never comes.
    private val unduckRunnable = Runnable {
        synchronized(this@AudioFocusCoordinator) {
            timedDucking = false
            applyDuckVolume()
        }
    }
    /**
     * Gives the focus request back once no track is left.
     *
     * Delayed on purpose: every track change makes the phone tear its media stream down and set up
     * a new one about 100 ms later, and abandoning the focus in that gap is two extra focus
     * transitions per song - this head unit answers a fresh request with a transient loss. Cancelled
     * by [acquire] and by a new request.
     */
    private val abandonRunnable = Runnable {
        synchronized(this@AudioFocusCoordinator) {
            if (active.isNotEmpty()) return@synchronized
            manager?.let { request?.abandon(it) }
            request = null
            requestedChannel = null
        }
    }
    private val listener = AudioManager.OnAudioFocusChangeListener { change ->
        synchronized(this) {
            runCatching { report("Audio: focus change=$change activeTracks=${active.size}") }
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    timedDucking = true
                    applyDuckVolume()
                    volumeHandler.removeCallbacks(unduckRunnable)
                    volumeHandler.postDelayed(unduckRunnable, DUCK_HOLD_MS)
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    volumeHandler.removeCallbacks(unduckRunnable)
                    timedDucking = false
                    applyDuckVolume()
                }
                // Keep CarPlay audio running on permanent or transient loss. Some head units do
                // not send a later gain callback after taking focus back.
                //
                // A transient loss is left alone on purpose. An earlier build answered it by
                // abandoning and re-requesting the MEDIA focus, so the unit would lift whatever
                // attenuation it had applied. That made this head unit's own media player the
                // focus owner instead: it took focus back ~200 ms after every request, and the
                // iPhone paused two or three seconds into every stream - from the wheel, from the
                // CarPlay screen and from the phone itself (field 2026-10-29 22:13: five stream
                // teardowns in two minutes, against none on the build before it). Do not
                // re-assert focus here.
            }
        }
    }

    @Synchronized
    fun acquire(track: AudioTrack, channel: AudioChannel, attributes: AudioAttributes) {
        if (channel == AudioChannel.NAVIGATION) return
        // A track arriving cancels a pending abandon: the stream that just ended is the one being
        // replaced, and holding the request through the swap keeps the unit's focus stable.
        volumeHandler.removeCallbacks(abandonRunnable)
        active[track] = Entry(channel, attributes)
        // Ducking is independent of holding focus: that is a separate switch, and a driver who
        // turned it off still expects a prompt to lower the music.
        if (enabled) refreshRequest()
        // A track that appears while the music is ducked starts at that same level, so it cannot
        // play loud under a prompt. Prompts and calls are never attenuated this way.
        if (channel == AudioChannel.MEDIA) {
            // Track volume stays at full; the duck is applied once, in the PCM path, so the
            // configured percent is linear and changing it never glitches the live track.
            runCatching { track.setStereoVolume(FULL_VOLUME, FULL_VOLUME) }
        }
    }

    @Synchronized
    fun release(track: AudioTrack) {
        if (active.remove(track) == null) return
        if (active.isNotEmpty()) {
            if (enabled) refreshRequest()
            return
        }
        // Every track change makes the phone tear the media stream down and set up a new one ~100 ms
        // later. Abandoning the focus in between and requesting it again is two extra focus
        // transitions per song, and this head unit reacts to each one (it answers a request with a
        // transient loss). Keep the request through the gap; only a real disconnect lets it go.
        if (!enabled) return
        volumeHandler.removeCallbacks(abandonRunnable)
        volumeHandler.postDelayed(abandonRunnable, ABANDON_DELAY_MS)
    }

    /**
     * The focus request follows the highest-priority active channel, but the MEDIA request is
     * deliberately NOT abandoned when a call appears. Abandoning it makes the head unit's audio
     * policy re-evaluate from scratch, which is what re-ducked media every few seconds during a
     * call. The call keeps its own GAIN_TRANSIENT request; media simply stays held underneath it.
     */
    private fun refreshRequest() {
        val primary = active.values.maxByOrNull { it.channel.focusPriority() }
        if (primary == null) {
            manager?.let { request?.abandon(it) }
            request = null
            requestedChannel = null
            return
        }
        val callActive = active.values.any { it.channel == AudioChannel.PHONE }
        if (request != null && (requestedChannel == primary.channel || (callActive && requestedChannel == AudioChannel.MEDIA))) {
            return
        }
        // Never abandon a MEDIA request to install a call request: the call gets its own, and the
        // media one keeps holding its place so the head unit has nothing to re-evaluate.
        val replacingMedia = requestedChannel == AudioChannel.MEDIA && primary.channel != AudioChannel.MEDIA
        if (!replacingMedia) {
            manager?.let { request?.abandon(it) }
        }
        val gain = when (primary.channel) {
            AudioChannel.MEDIA -> AudioManager.AUDIOFOCUS_GAIN
            AudioChannel.PHONE -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            AudioChannel.ASSISTANT -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            AudioChannel.NAVIGATION -> return
        }
        val next = AudioFocusRequestCompat(gain, primary.attributes, listener, Handler(Looper.getMainLooper()))
        request = next
        requestedChannel = primary.channel
        val result = manager?.let(next::request)
        val line = "Audio: focus requested channel=${primary.channel} gain=$gain granted=$result activeTracks=${active.size}"
        Log.i(TAG, line)
        runCatching { report(line) }
    }

    private fun setVolume(volume: Float) {
        // Only ever move toward the target once: repeated duck callbacks must not multiply.
        if (volume == appliedVolume) return
        appliedVolume = volume
        // Music only. Turning down the prompt that caused the duck would defeat its purpose, and a
        // call's audio must never be attenuated.
        val media = active.entries.filter { it.value.channel == AudioChannel.MEDIA }
        runCatching { report("Audio: duck gain=$volume mediaTracks=${media.size}/${active.size}") }
        // The PCM path (applyMediaGain) is the ONLY attenuation we apply. Moving the track's own
        // volume on a live track glitches/stutters the music on this head unit, and some units pin
        // an app track at 100 % and ignore setStereoVolume() entirely.
    }

    /**
     * Current gain applied to our media tracks.
     *
     * The PCM path scales music samples by this: some head units pin an app track's volume at
     * 100 % and ignore setStereoVolume(), so scaling the samples is the only duck that works on
     * every unit.
     */
    @Synchronized
    fun currentMediaGain(): Float = appliedVolume

    /**
     * Forces the music tracks back to full level, whatever the duck bookkeeping believes.
     *
     * Used when a call ends. [setVolume] deliberately does nothing when the target equals
     * [appliedVolume], which assumes the head unit never touched our tracks - and that assumption
     * is exactly what fails here: the car lowers the media path for a call, our own flag still says
     * "full", and the driver is left with quiet music after hanging up (field report 2026-10-20).
     * A reset writes the level to every media track unconditionally.
     */
    fun resetPlaybackVolume(reason: String) {
        synchronized(this) {
            volumeHandler.removeCallbacks(unduckRunnable)
            timedDucking = false
            guidanceDucking = false
            appliedVolume = FULL_VOLUME
            runCatching { report("Audio: music level forced to full ($reason)") }
            active.entries.filter { it.value.channel == AudioChannel.MEDIA }
                .forEach { (track, _) -> runCatching { track.setStereoVolume(FULL_VOLUME, FULL_VOLUME) } }
        }
    }

    /**
     * The phone's own duckAudio command: lower the music for [durationMs] and then bring it back.
     *
     * CarPlay sends this when one of iOS's own sounds (a camera shutter, a notification, Siri)
     * should be heard over ours, and the accessory is expected to honour it. Ignoring it left the
     * head unit's focus callback as the only thing that ever lowered our music - and when that
     * callback's matching restore never arrived, the music stayed quiet for the rest of the drive
     * (field report: taking a photo ducked the volume and it did not come back).
     */
    fun duckFor(durationMs: Long) {
        synchronized(this) {
            timedDucking = true
            applyDuckVolume()
            volumeHandler.removeCallbacks(unduckRunnable)
            volumeHandler.postDelayed(unduckRunnable, durationMs.coerceIn(200L, DUCK_HOLD_MS))
        }
    }

    /** The phone's unduckAudio command, or the end of the window we were given. */
    fun unduck() {
        synchronized(this) {
            volumeHandler.removeCallbacks(unduckRunnable)
            timedDucking = false
            applyDuckVolume()
        }
    }

    /**
     * A navigation prompt is playing. Guidance is the one duck we observe exactly, so the music
     * comes back the moment the prompt ends even if nobody sent us a duck request. Only MEDIA
     * tracks move: call audio is never attenuated.
     */
    fun setGuidanceDucking(active: Boolean) {
        synchronized(this) {
            if (guidanceDucking == active) return
            guidanceDucking = active
            applyDuckVolume()
        }
    }

    private fun applyDuckVolume() {
        val target = if (guidanceDucking || timedDucking) duckVolume() else FULL_VOLUME
        runCatching { report("Audio: duck guidance=$guidanceDucking timed=$timedDucking target=$target") }
        setVolume(target)
    }

    /**
     * Re-applies the current duck level from the live setting.
     *
     * The duck percent is read per prompt, but a change made WHILE a prompt is playing (or while
     * the head unit holds a duck) used to wait for the next prompt - the driver saw "the setting
     * only takes effect after reconnecting" (field report 2026-10-29). The settings page calls
     * this through AndroidMediaSink.refreshDuckLevels() so the new level is heard at once.
     */
    fun refreshDuckLevel() {
        synchronized(this) { applyDuckVolume() }
    }

    private fun AudioChannel.focusPriority(): Int = when (this) {
        AudioChannel.MEDIA -> 3
        AudioChannel.PHONE -> 2
        AudioChannel.ASSISTANT -> 1
        AudioChannel.NAVIGATION -> 0
    }

    companion object {
        const val TAG = "DiPlay-AudioFocus"
        const val FULL_VOLUME = 1f
        const val DUCK_PERCENT_MIN = 10
        const val DUCK_PERCENT_MAX = 100
        /** 10% maps to this much attenuation; the curve is dB-linear so each step is audible. */
        private const val DUCK_MAX_ATTENUATION_DB = 24.0
        const val DEFAULT_DUCK_PERCENT = 60
        /** How long our own duck survives without a restore callback from the head unit. */
        const val DUCK_HOLD_MS = 12_000L
        /** How long a focus request outlives its last track, so a track swap does not flicker it. */
        const val ABANDON_DELAY_MS = 1_500L
    }
}

/**
 * Android rendering backend for the CarPlay media engine. Video frames are
 * decoded with MediaCodec onto a Surface; audio streams are decoded to PCM and
 * played through AudioTrack. Each audio stream keeps its own track and usage so
 * media and navigation guidance stay independently routable. Call [close]
 * when the session tears down.
 */
class AndroidMediaSink(
    surface: Surface? = null,
    private val videoWidth: Int = 1280,
    private val videoHeight: Int = 720,
    private val preferSoftwareHevcDecoder: Boolean = false,
    // ---- diplay audio pipeline parameters ----
    private val advancedAudioChannelMapping: Boolean = false,
    private val audioFocusEnabled: Boolean = false,
    private val mediaChannel: Int = 0,
    private val navigationChannel: Int = 0,
    context: Context? = null,
    private val navigationStreamType: Int = AudioChannelMapper.DEFAULT_NAVIGATION_STREAM_TYPE,
    onScreenStreamActiveChanged: ((Int, Boolean) -> Unit)? = null,
    private val mediaBufferMillis: Int = MediaAudioBuffer.DEFAULT_MILLIS,
    /** Navigation/assistant prompt AudioTrack capacity; independent from music. */
    private val navigationBufferMillis: Int = MediaAudioBuffer.DEFAULT_PROMPT_BUFFER_MILLIS,
    private val onAudioDiagnostic: (String) -> Unit = {},
    /** True while any music ("media") audio stream is running; called from media threads. */
    private val onMediaAudioChanged: (Boolean) -> Unit = {},
    /** Session id of the playing music AudioTrack, 0 when it goes away. */
    private val onMediaTrackSession: ((Int) -> Unit)? = null,
    /** Called once when the music head starts moving again after a stall. */
    private val onMediaHeard: (() -> Unit)? = null,
    /** True while any navigation-guidance stream is playing; called from media threads. */
    private val onNavigationGuidanceChanged: (Boolean) -> Unit = {},
    /** Music level (percent) while a prompt plays or the phone asks us to duck. */
    private val navDuckPercent: () -> Int = { AudioFocusCoordinator.DEFAULT_DUCK_PERCENT },
    /** Call start level: 120 ms over Wi-Fi so the iPhone's burst does not break the call, 0 over USB. */
    private val callBufferMillis: Int = 0,
    /** Which microphone-array channel the call uplink uses; read at each call. */
    private val callMicChannel: () -> Int = { CallMicChannel.AUTO },
    /** Wired (USB/NCM) session: required to force the car's call audio mode when BT is off. */
    private val wiredTransport: Boolean = true,
    /** Run DiPlay's own WebRTC AECM on call captures, default off for BYD. */
    private val callEchoCancellation: () -> Boolean = { false },
    /** True = capture microphone via generic AudioSource.MIC and skip car call audio mode. */
    private val microphoneGenericPath: Boolean = false,
    // ---- Oushang video pipeline parameters (unchanged) ----
    private val videoPacingDelayMillis: Int = 0,
    private val mainVideoFrameRate: Int = 0,
    private val vendorLowLatencyDecoder: Boolean = false,
    private val mtkDecoderTuningEnabled: Boolean = false,
) : MediaSink {
    companion object {
        /** Live sinks, so a settings change can re-apply the duck without a reconnect. */
        private val liveSinks = java.util.concurrent.CopyOnWriteArrayList<AndroidMediaSink>()

        /** Re-applies the navigation-duck level on every live sink (settings changed). */
        fun refreshDuckLevels() {
            liveSinks.forEach { runCatching { it.refreshDuckLevel() } }
        }

        const val TELEPHONY_AUDIO_TYPE = "telephony"
        /** The instruction-card stream (CarPlayHostActivity.SCREEN_TYPE_ALT_CARD). */
        private const val CARD_STREAM_TYPE = 112
/** Main screen stream; its decoder must stay on hardware, never the software fallback. */
private const val MAIN_STREAM_TYPE = 110
        /**
         * What the card decoder is asked to allocate, instead of the panel's 1920x720.
         *
         * The card display is a 480x208 picture and the phone has never reported a card canvas
         * anywhere near the panel size (the tallest seen, a junction view, is still ~480x300), so
         * declaring the panel size there only reserves output buffers this MTK unit cannot spare
         * while three streams are live. The picture itself follows the stream's SPS, not this
         * request: at 1920x720 the decoder already reported coded=480x208 in the field.
         */
        private const val CARD_DECODER_WIDTH = 960
        private const val CARD_DECODER_HEIGHT = 600
    }

    /** Re-applies the duck level so a setting change is heard at once, without reconnecting. */
    fun refreshDuckLevel() {
        audioFocusCoordinator.refreshDuckLevel()
    }

    private val appContext = context?.applicationContext
    private val audioManager = appContext?.getSystemService(AudioManager::class.java)
    private val audioFocusCoordinator = AudioFocusCoordinator(
        appContext,
        audioFocusEnabled,
        navDuckPercent,
        onAudioDiagnostic,
    )

    init {
        // Registered after the coordinator exists, so refreshDuckLevels() can never race its init.
        liveSinks.add(this)
    }

    private val mediaAudioTypes = mutableSetOf<AudioStreamId>()
    private val navigationIds = mutableSetOf<AudioStreamId>()
    /** CarPlay call ring/alert streams; used to reinterpret the wheel's call keys during ringing. */
    private val alertAudioIds = java.util.concurrent.ConcurrentHashMap.newKeySet<AudioStreamId>()
    /** CarPlay telephony audio streams; an answered call. */
    private val telephonyAudioIds = java.util.concurrent.ConcurrentHashMap.newKeySet<AudioStreamId>()
    /** Far-end call audio per telephony stream, for the microphone's echo canceller. */
    private val callEchoReferences = ConcurrentHashMap<AudioStreamId, EchoReference>()
    private val audioRenderers = ConcurrentHashMap<AudioStreamId, AudioRenderer>()
    private val microphoneUplinks = ConcurrentHashMap<AudioStreamId, MicrophoneUplink>()
    private val audioModeLock = Any()
    private var communicationModeStream: AudioStreamId? = null
    private var savedAudioMode = AudioManager.MODE_NORMAL
    /**
     * The head unit's music level just before a call started.
     *
     * This car's audio policy lowers the music stream while a call runs (that is what makes the
     * prompt/duck handling audible at all), and does not always put it back when the call ends:
     * the driver hears quiet music afterwards, disconnecting does not help, and only a reconnect
     * restores it (field report 2026-10-20). The level is not ours to guess, so it is snapshotted
     * here and re-applied once the call is really over.
     */
    private var savedMusicVolume: Int? = null

    /** Whether the head unit had the music stream muted before the call (it can mute without changing the level). */
    private var savedMusicMuted = false

    /** When that snapshot was taken; an old one must never overwrite a level the driver set since. */
    private var savedMusicVolumeAtMs = 0L
    // Re-asserts the audio mode after a call; separate from AudioFocusCoordinator's handler,
    // which only drives the media duck.
    private val audioModeHandler = Handler(Looper.getMainLooper())

    /** How long to wait before re-asserting the audio mode after a call (see restoreAudioMode). */
    private val AUDIO_MODE_REASSERT_MS = 750L

    /** A later pass that restores the music level even when the head unit kept its call mode. */
    private val AUDIO_MODE_LATE_CHECK_MS = 5_000L

    /** How long a pre-call music snapshot stays usable. */
    private val MUSIC_SNAPSHOT_TTL_MS = 120_000L

    /** How often the head unit's audio mode is sampled to catch calls that never reach our streams. */
    private val AUDIO_MODE_POLL_MS = 1_500L

    /**
     * Last audio mode seen by the poll.
     *
     * Calls the head unit handles itself (its own phone app over Bluetooth HFP) never open a
     * telephony stream of ours, so the snapshot/restore that hangs off `onMicrophoneStarted` never
     * ran for them - and those are the calls where the driver reports the music level dropping and
     * staying down. The mode is the only channel that covers both kinds.
     */
    @Volatile private var polledAudioMode = AudioManager.MODE_NORMAL
    private val audioModePoll = object : Runnable {
        override fun run() {
            runCatching { pollAudioMode() }
            if (!closedForPoll) audioModeHandler.postDelayed(this, AUDIO_MODE_POLL_MS)
        }
    }
    @Volatile private var closedForPoll = false

    /**
     * Last moment navigation PCM with real signal energy was handed to the navigation track.
     *
     * The guidance stream's start/stop edges are not proof that a prompt is audible: on this head
     * unit the stream stays open far longer, and the volume keys were then routed to guidance for
     * as long as it lived (driver could not change the music; the guidance level itself drifted
     * down as he pressed the keys, 2026-10-20). Actual PCM content is the honest signal, not just
     * a successful write: phones also write silent / very low-level keepalive navigation PCM,
     * which used to hold this timestamp forever (2026-12-19). AudioRenderer only calls
     * [onNavigationAudioFrame] for chunks passing [NavigationPcmGate].
     */
    @Volatile private var lastNavigationPcmAtMs = 0L
    /** Last time a microphone stream was open; also set when it closes to keep a short window. */
    @Volatile private var lastMicrophoneAtMs = 0L
    /** Streams whose microphone is still open; Siri can hold one for longer than the window. */
    private val openMicrophoneIds = mutableSetOf<AudioStreamId>()

    fun onNavigationAudioFrame() {
        lastNavigationPcmAtMs = SystemClock.elapsedRealtime()
    }

    /** True while audible-energy guidance PCM was recently written, not merely while its stream is open. */
    fun navigationAudioActive(windowMs: Long = 2_500L): Boolean {
        val last = lastNavigationPcmAtMs
        return last != 0L && SystemClock.elapsedRealtime() - last <= windowMs
    }

    /**
     * Called from the host's guidance poll while actual navigation PCM is flowing.
     *
     * This is the one place that gives the car a navigation focus target and applies the music
     * duck. Driving it from the stream edge left both alive for the whole stream, so the wheel
     * volume keys could lower navigation long after the prompt had finished. Using PCM bounds
     * both to the spoken phrase while still allowing separate navigation/media adjustment.
     */
    fun setNavigationPromptActive(active: Boolean, requestFocus: Boolean = true) {
        if (active) {
            if (requestFocus) requestNavigationFocus() else abandonNavigationFocus()
            audioFocusCoordinator.setGuidanceDucking(true)
        } else {
            abandonNavigationFocus()
            audioFocusCoordinator.setGuidanceDucking(false)
        }
    }

    /**
     * True while a CarPlay microphone stream is open or just closed.
     *
     * Siri listens through this stream, and while the assistant UI is up the navigation video can
     * legitimately sit on one static picture. The video-freeze watchdog uses this to avoid
     * treating a Siri screen as a frozen CarPlay session.
     */
    fun microphoneActive(windowMs: Long = 3_000L): Boolean {
        if (synchronized(openMicrophoneIds) { openMicrophoneIds.isNotEmpty() }) return true
        val last = lastMicrophoneAtMs
        return last != 0L && SystemClock.elapsedRealtime() - last <= windowMs
    }

    /**
     * True while the head unit reports a call mode (ringing, in call or in communication).
     *
     * Both a car-HFP call and a CarPlay telephony stream leave the navigation picture static for
     * as long as the call lasts. The video-freeze watchdog must not mistake that for a frozen
     * session and restart CarPlay in the middle of a call.
     */
    fun callActive(): Boolean = polledAudioMode != AudioManager.MODE_NORMAL

    /** True while the iPhone's call-ring/alert stream is open (incoming call UI). */
    fun ringingActive(): Boolean = alertAudioIds.isNotEmpty()

    /** True while CarPlay telephony audio is open (an answered call). */
    fun telephonyAudioActive(): Boolean = telephonyAudioIds.isNotEmpty()

    init {
        // Sampled from the very first frame of the session, so a call that started before the
        // session (or that the head unit handles itself) still has its "before" level recorded.
        if (audioManager != null) {
            audioModeHandler.post(audioModePoll)
            // One line at start so a report proves the poll is alive even when no call happens.
            onAudioDiagnostic(
                "Audio: mode poll started, mode=${runCatching { audioManager?.mode }.getOrNull()} " +
                    "music=${runCatching { audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrNull()}",
            )
        }
    }
    private val screenStateLock = Any()
    private val activeScreenTypes = mutableSetOf<Int>()
    private var defaultSurface = surface
    @Volatile private var screenStreamActiveChanged = onScreenStreamActiveChanged
    private val surfaces = ConcurrentHashMap<Int, Surface>()
    private val videoDecoders = ConcurrentHashMap<Int, VideoDecoder>()
    // Surface capture, worker publication, retirement and detach snapshots share one ownership boundary.
    // Native codec work and waits never run under this lock.
    private val videoOwnershipLock = Any()
    private var videoClosed = false
    private val videoReleasedListeners = ArrayList<() -> Unit>()
    // Closed decoders whose workers may still hold a codec on a surface until they exit; a surface
    // detach also waits for them.
    private val closingVideoDecoders = ConcurrentHashMap.newKeySet<VideoDecoder>()
    // How long a surface detach waits for decoders to confirm, and then for an unconfirmed one to exit
    // after it is closed. Variables so tests can shorten them.
    internal var detachTimeoutNanos = 2_000_000_000L
    internal var detachGraceNanos = 500_000_000L
    private val pendingVideoCodec = ConcurrentHashMap<Int, VideoCodec>()
    private val videoRecoveryHandlers = ConcurrentHashMap<Int, () -> Unit>()
    private val videoDiagnosticHandlers = ConcurrentHashMap<Int, (String) -> Unit>()
    private val recoveryPending = AtomicBoolean(false)
    // Extra decoders draw the same stream on other surfaces, such as the centre card.
    private val mirrorLock = Any()
    private val mirrorSurfaces = HashMap<Pair<Int, String>, Surface>()
    private val mirrorDecoders = HashMap<Pair<Int, String>, VideoDecoder>()
    private val lastVideoConfig = ConcurrentHashMap<Int, Pair<VideoCodec, ByteArray>>()
    private val recoveryExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "carplay-video-recovery").apply { isDaemon = true }
    }

    override fun setVideoRecoveryHandler(type: Int, handler: () -> Unit) {
        videoRecoveryHandlers[type] = handler
    }

    override fun setVideoDiagnosticHandler(type: Int, handler: (String) -> Unit) {
        videoDiagnosticHandlers[type] = handler
    }

    private fun requestVideoRecovery(type: Int) {
        if (!recoveryPending.compareAndSet(false, true)) return
        try {
            recoveryExecutor.execute {
                try { videoRecoveryHandlers[type]?.invoke() }
                catch (error: Exception) { Log.w("xcertplay-usb", "Video keyframe request failed", error) }
                finally { recoveryPending.set(false) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { recoveryPending.set(false) }
    }

    fun setSurface(type: Int, surface: Surface) {
        synchronized(videoOwnershipLock) {
            if (videoClosed) return
            surfaces[type] = surface
            videoDecoders[type]?.setSurface(surface)
        }
    }

    fun clearSurface(type: Int, surface: Surface) {
        synchronized(videoOwnershipLock) {
            if (surfaces.remove(type, surface)) videoDecoders[type]?.setSurface(null)
        }
    }

    /**
     * Starts moving every decoder of this sink off [surface], which a SurfaceHolder destroy callback must
     * not return before. Each worker decides from the surface its codec actually renders to, after any
     * surface change queued before this: one already elsewhere has nothing to do. With [parkMain] the
     * main-screen decoder moves to an offscreen consumer it owns and keeps its state (smooth video, so the
     * picture can return at once); other decoders are released. Decoders closed earlier whose workers have
     * not exited yet are waited for too. [SurfaceDetach.await] returns the result.
     */
    fun beginSurfaceDetach(surface: Surface, parkMain: Boolean): SurfaceDetach {
        val deadline = System.nanoTime() + detachTimeoutNanos
        val requests = ArrayList<SurfaceDetachRequest>()
        val steps = ArrayList<() -> Boolean>()
        synchronized(videoOwnershipLock) {
            surfaces.entries.removeIf { it.value === surface } // future workers must not start on it
            if (defaultSurface === surface) defaultSurface = null
            for ((type, decoder) in videoDecoders.entries.toList()) {
                val request = decoder.requestDetach(surface, park = parkMain && type == MAIN_SCREEN_TYPE)
                requests += request
                steps += { settleDetach(type, decoder, request, deadline) }
            }
            closingVideoDecoders.removeIf { it.exited }
            closingVideoDecoders.toList().forEach { closing -> steps += { closing.awaitExitUntil(deadline + detachGraceNanos) } }
        }
        return SurfaceDetach(requests, steps)
    }

    /** A surface detach in flight across one sink's decoders; see [beginSurfaceDetach]. */
    class SurfaceDetach internal constructor(
        internal val requests: List<SurfaceDetachRequest>,
        private val steps: List<() -> Boolean>,
    ) {
        /**
         * Waits until every decoder has let go of the surface (moved, parked, released, or its worker
         * exited). False when one did not confirm in time and its worker, closed then, did not exit within
         * the grace period either; nothing more can be done from here, as with any native call that hangs.
         */
        fun await(): Boolean = steps.map { it() }.all { it }
    }

    private fun settleDetach(type: Int, decoder: VideoDecoder, request: SurfaceDetachRequest, deadline: Long): Boolean {
        if (decoder.awaitDetach(request, deadline)) return true
        Log.w("xcertplay-usb", "Video detach not confirmed in time type=$type; closing that decoder")
        videoDiagnosticHandlers[type]?.invoke("surface detach not confirmed; decoder closed")
        // The stream's next frame starts a fresh decoder on no surface, so it cannot compete for this one.
        retire(type, decoder)
        return decoder.awaitExitUntil(deadline + detachGraceNanos)
    }

    /** Closes a stream's decoder and keeps it visible to surface detaches until its worker exits. */
    private fun retire(type: Int, decoder: VideoDecoder) {
        synchronized(videoOwnershipLock) {
            // A timed-out detach can reach here after the worker has already completed cleanup. Its
            // onExit removed both registrations; do not republish it after its sole release notification.
            if (videoDecoders[type] !== decoder && decoder !in closingVideoDecoders) return
            closingVideoDecoders += decoder
            videoDecoders.remove(type, decoder)
            decoder.close()
        }
    }

    /** After [close], waits up to [timeoutMillis] for this sink's decoders to release their codecs. */
    fun awaitVideoReleased(timeoutMillis: Long): Boolean {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        val closing = synchronized(videoOwnershipLock) { closingVideoDecoders.toList() }
        return closing.map { it.awaitExitUntil(deadline) }.all { it }
    }

    /** After [close], observes actual release of the tracked stream codecs, outside ownership locks. */
    fun whenVideoReleased(onReleased: () -> Unit) {
        val alreadyReleased = synchronized(videoOwnershipLock) {
            check(videoClosed) { "close before observing video release" }
            if (videoDecoders.isEmpty() && closingVideoDecoders.isEmpty()) true
            else {
                videoReleasedListeners += onReleased
                false
            }
        }
        if (alreadyReleased) runCatching(onReleased)
    }

    private fun onVideoDecoderExit(decoder: VideoDecoder) {
        val listeners = synchronized(videoOwnershipLock) {
            closingVideoDecoders -= decoder
            videoDecoders.entries.removeIf { it.value === decoder }
            if (videoClosed && videoDecoders.isEmpty() && closingVideoDecoders.isEmpty()) {
                videoReleasedListeners.toList().also { videoReleasedListeners.clear() }
            } else emptyList()
        }
        listeners.forEach { runCatching(it) }
    }

    /** True when this sink paces main-screen frames (smooth video); fixed for its lifetime. */
    val videoPacingEnabled: Boolean get() = videoPacingDelayMillis > 0

    /** Requests a keyframe for stream [type], e.g. after its surface came back. */
    /** Running totals of the main screen's decoder for a live FPS counter; null while it has none. */
    fun liveVideoCounters(): LiveVideoCounters? = videoDecoders[MAIN_SCREEN_TYPE]?.liveCounters()

    fun refreshPicture(type: Int) {
        videoDecoders[type]?.refreshPicture()
    }

    /**
     * Also decodes stream [type] onto [surface] with its own decoder, one per [key], which
     * starts at the next keyframe it asks for; null stops it. The stream's own surface is not affected.
     */
    fun setMirrorSurface(type: Int, key: String, surface: Surface?) {
        synchronized(videoOwnershipLock) {
            if (videoClosed) return
            val id = type to key
            synchronized(mirrorLock) {
                mirrorDecoders.remove(id)?.close()
                if (surface == null) {
                    mirrorSurfaces.remove(id)
                    return
                }
                mirrorSurfaces[id] = surface
            }
            lastVideoConfig[type]?.let { (codec, data) -> mirrorDecoders(type).forEach { it.configure(codec, data) } }
        }
    }

    private fun mirrorDecoders(type: Int): List<VideoDecoder> = synchronized(videoOwnershipLock) {
        if (videoClosed) return emptyList()
        synchronized(mirrorLock) {
            if (mirrorSurfaces.isEmpty()) return emptyList()
            mirrorSurfaces.filterKeys { it.first == type }.map { (id, surface) ->
                mirrorDecoders.getOrPut(id) { newVideoDecoder(type, surface, " stream=$type mirror=${id.second}") }
            }
        }
    }

    fun setScreenStreamActiveChangedListener(listener: ((Int, Boolean) -> Unit)?) {
        synchronized(screenStateLock) {
            screenStreamActiveChanged = listener
            activeScreenTypes.forEach { listener?.invoke(it, true) }
        }
    }

    override fun onVideoCodec(type: Int, codec: VideoCodec) {
        synchronized(videoOwnershipLock) {
            if (!videoClosed) pendingVideoCodec[type] = codec
        }
    }

    override fun onVideoConfig(type: Int, codecData: ByteArray) {
        synchronized(videoOwnershipLock) {
            if (videoClosed) return
            val codec = pendingVideoCodec[type] ?: VideoCodec.H264
            lastVideoConfig[type] = codec to codecData
            videoDecoder(type).configure(codec, codecData)
            mirrorDecoders(type).forEach { it.configure(codec, codecData) }
        }
    }

    override fun onVideoFrame(type: Int, naluBytes: ByteArray) {
        synchronized(videoOwnershipLock) {
            if (videoClosed) return
            videoDecoder(type).submit(naluBytes)
            mirrorDecoders(type).forEach { it.submit(naluBytes) }
        }
    }

    override fun onVideoFrame(type: Int, naluBytes: ByteArray, senderNanos: Long, arrivalNanos: Long) {
        synchronized(videoOwnershipLock) {
            if (videoClosed) return
            videoDecoder(type).submit(naluBytes, senderNanos, arrivalNanos)
            mirrorDecoders(type).forEach { it.submit(naluBytes) }
        }
    }

    override fun onScreenStreamActive(type: Int, active: Boolean) {
        synchronized(videoOwnershipLock) {
            if (videoClosed) return
            if (!active) {
                videoRecoveryHandlers.remove(type)
                videoDiagnosticHandlers.remove(type)
                videoDecoders[type]?.let { retire(type, it) }
                synchronized(mirrorLock) {
                    mirrorDecoders.keys.filter { it.first == type }.forEach { mirrorDecoders.remove(it)?.close() }
                }
                lastVideoConfig.remove(type)
                pendingVideoCodec.remove(type)
            }
        }
        synchronized(screenStateLock) {
            if (active) activeScreenTypes.add(type) else activeScreenTypes.remove(type)
            screenStreamActiveChanged?.invoke(type, active)
        }
    }

    override fun audioPlaybackSample(id: AudioStreamId): Int? =
        audioRenderers[id]?.playedRtpSample()

    override fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) {
        // NOTE (2026-10-18, do NOT reintroduce): the iPhone's media stream used to be dropped
        // outright when "music via car Bluetooth" was on, on the theory that iOS would then play
        // the music over the head unit's own A2DP. It never does: the phone keeps media inside
        // CarPlay while the accessory advertises audio, so the cabin went silent with the head
        // unit's volume already at maximum (field: streamMusic=15/15, musicActive=false, stream 102
        // opened and dropped). Refusing the stream in the SETUP is worse still - iOS re-requests it
        // in a loop and the media remote churns through skip commands. Media audio is therefore
        // always rendered; the switch now only governs who owns the media keys and focus.
        // The echo reference is created before the renderer so the very first PCM block the
        // speaker plays is already in the ring: a call that starts mid-sentence still cancels.
        if (format.audioType == "telephony" && callEchoCancellation() && format.sampleRate > 0) {
            callEchoReferences[id] = EchoReference(format.sampleRate)
            onAudioDiagnostic(
                "Audio: call echo reference on (${format.sampleRate} Hz, " +
                    "sourceEchoCanceller=${if (AcousticEchoCanceler.isAvailable()) "yes" else "no"})",
            )
        }
        audioRenderer(id, format).apply { setFirstSample(firstSample) }.start()
        if (format.audioType == "alert") alertAudioIds.add(id)
        if (format.audioType == "telephony") telephonyAudioIds.add(id)
        if (format.audioType == "media") updateMediaAudio(id, true)
        updateNavigationAudio(id, format, true)
    }

    override fun onAudioRtp(id: AudioStreamId, format: AudioFormat, rtp: ByteArray, sample: Int) {
        if (format.audioType == "media" && !mediaAudioTypes.contains(id)) updateMediaAudio(id, true)
        audioRenderer(id, format).submit(rtp, sample)
    }

    override fun onAudioStopped(id: AudioStreamId) {
        val wasMedia = mediaAudioTypes.contains(id)
        alertAudioIds.remove(id)
        telephonyAudioIds.remove(id)
        audioRenderers.remove(id)?.close()
        callEchoReferences.remove(id)
        updateMediaAudio(id, false)
        updateNavigationAudio(id, null, false)
        // Who stopped the music matters more than that it stopped: the phone pauses on its own
        // here, and the head unit's state at that instant separates the causes - a call
        // (mode != 0), the car's Bluetooth taking the media back (a2dp/sco on), or neither, which
        // leaves the phone itself (field 2026-10-29: music paused 2-3 s into every stream).
        if (wasMedia) reportMediaStopped(id)
        // A call or announcement stream ending is the moment the music has to be back at full
        // level. The mode poll cannot be trusted for this head unit: it never reports a call at all
        // (no "call detected" line in a whole day of logs), so a level the call lowered used to
        // survive until the next reconnect.
        if (!wasMedia) audioFocusCoordinator.resetPlaybackVolume("非媒体流结束 $id")
    }

    private fun reportMediaStopped(id: AudioStreamId) {
        val manager = audioManager ?: return
        val snapshot = runCatching {
            "mode=${manager.mode} music=${manager.getStreamVolume(AudioManager.STREAM_MUSIC)}" +
                " musicActive=${manager.isMusicActive} a2dp=${manager.isBluetoothA2dpOn}" +
                " sco=${manager.isBluetoothScoOn}"
        }.getOrDefault("unavailable")
        onAudioDiagnostic("Audio: media stream stopped $id $snapshot")
    }

    private fun updateMediaAudio(id: AudioStreamId, active: Boolean) {
        val (before, after) = synchronized(mediaAudioTypes) {
            val before = mediaAudioTypes.isNotEmpty()
            if (active) mediaAudioTypes.add(id) else mediaAudioTypes.remove(id)
            before to mediaAudioTypes.isNotEmpty()
        }
        if (before != after) onMediaAudioChanged(after)
    }

    private fun isNavigationGuidance(format: AudioFormat): Boolean {
        val mode = if (advancedAudioChannelMapping) {
            AudioChannelMappingMode.AUTOMOTIVE_BUS
        } else {
            AudioChannelMappingMode.MOBILE_COMPATIBLE
        }
        return AudioChannelMapper.map(
            audioType = format.audioType,
            payloadType = format.payloadType,
            mode = mode,
            navigationStreamType = navigationStreamType,
        ).channel == AudioChannel.NAVIGATION
    }

    /** Tracks any playing navigation-guidance stream; edge transitions fire the callback. */
    private fun updateNavigationAudio(id: AudioStreamId, format: AudioFormat?, active: Boolean) {
        val (before, after) = synchronized(navigationIds) {
            val before = navigationIds.isNotEmpty()
            if (active) {
                if (format != null && isNavigationGuidance(format)) navigationIds.add(id)
            } else {
                navigationIds.remove(id)
            }
            before to navigationIds.isNotEmpty()
        }
        if (before != after) {
            // Diagnostic for the duck question (field 2026-11-03): the app's PCM gain is logged
            // separately; this line shows whether the head unit also lowers the music stream.
            if (after) {
                runCatching {
                    val manager = audioManager
                    if (manager != null) {
                        val level = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
                        val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        onAudioDiagnostic(
                    "Audio: nav prompt, music stream=$level/$max " +
                        "duckPercent=${navDuckPercent()}%",
                )
                    }
                }
            }
            // Focus, volume-key routing and the music duck are driven by actual guidance PCM in
            // setNavigationPromptActive(), not by this stream edge: the stream can stay open long
            // after the last spoken word, and keeping the navigation focus for that whole time is
            // what let a driver lower the navigation level while trying to change the music.
            onNavigationGuidanceChanged(after)
        }
    }

    /**
     * Guidance prompts briefly hold transient (ducking) focus so the head unit treats the
     * navigation stream as the active volume target. On units that route steering-wheel
     * keys by audio focus this makes them adjust guidance volume during prompts.
     */
    @Volatile private var navigationFocusRequest: Any? = null

    private fun requestNavigationFocus() {
        val manager = audioManager ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (navigationFocusRequest != null) return
        // Pure usage, as this request has always been.
        //
        // Describing it with the legacy stream type as well was tried earlier on 2026-10-30 and
        // reverted: with the audio switch off this is the path that already works, and a legacy
        // stream makes some head units read the request as plain media, which lets the car's own
        // player pull focus back. The volume-key routing does not need it - with the switch off
        // the guidance track already plays on that channel, and with it on the keys are steered
        // by CarPlayHostActivity from the prompt PCM, not by this request.
        val channel = navigationChannel
        val attributes = android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val request = android.media.AudioFocusRequest.Builder(
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
        )
            .setAudioAttributes(attributes)
            .build()
        val result = manager.requestAudioFocus(request)
        // The channel's own volume is part of the report: if the unit ignores the stream, the
        // level here never moves and adjusting it from the wheel cannot change the prompt.
        val level = runCatching {
            "vol[$channel]=${manager.getStreamVolume(channel)}/${manager.getStreamMaxVolume(channel)}"
        }.getOrDefault("vol=?")
        val route = "usage"
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            navigationFocusRequest = request
            Log.i("DiPlay-NavFocus", "navigation focus granted ($route)")
            onAudioDiagnostic("Audio: nav focus granted ($route) $level")
        } else {
            Log.w("DiPlay-NavFocus", "navigation focus denied result=$result ($route)")
            onAudioDiagnostic("Audio: nav focus denied result=$result ($route)")
        }
    }

    private fun abandonNavigationFocus() {
        val manager = audioManager ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val had = navigationFocusRequest != null
        navigationFocusRequest?.let { manager.abandonAudioFocusRequest(it as android.media.AudioFocusRequest) }
        navigationFocusRequest = null
        if (had) onAudioDiagnostic("Audio: nav focus released")
    }

    override fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) {
        // This callback runs on the downlink thread; microphone failures must not stop playback.
        try {
            lastMicrophoneAtMs = SystemClock.elapsedRealtime()
            synchronized(openMicrophoneIds) { openMicrophoneIds.add(id) }
            // Snapshot the media level before the car lowers it for the call. The mode poll cannot
            // do this on this head unit - it never reports a call at all - so the snapshot never
            // existed and a lowered stream level survived the hang-up. CarPlay mirrors that level
            // onto the iPhone's own volume, which is why the driver saw "手机音量被调到 50%".
            snapshotMusicVolume("microphone started")
            if (config.audioType == "telephony") {
                val softwareAec = callEchoCancellation()
                if (!microphoneGenericPath) {
                    enterCommunicationMode(id)
                    // Two cancellers must never run at once. When DiPlay cancels in software the head
                    // unit stays in MODE_IN_COMMUNICATION (what the AudioTrack/AudioRecord pair already
                    // asked for); switching the car into its own phone mode stays available as the
                    // alternative for a build where the software canceller is switched off.
                    CarCallAudioMode.enter(
                        appContext,
                        audioManager,
                        onAudioDiagnostic,
                        useCarCallMode = !softwareAec,
                        wired = wiredTransport,
                    )
                } else {
                    onAudioDiagnostic("Microphone: generic path, skipping car call audio mode")
                }
                // Normally the downlink SETUP created it. A call whose microphone opens before its
                // first downlink packet still gets a ring, so the canceller is never skipped for
                // the whole call; the frames before the first PCM simply pass through.
                if (softwareAec && !callEchoReferences.containsKey(id)) {
                    callEchoReferences[id] = EchoReference(config.sampleRate)
                }
            }
            val uplink = microphoneUplinks.computeIfAbsent(id) {
                MicrophoneUplink(
                    config,
                    onAudioDiagnostic,
                    channelMode = if (config.audioType == "telephony") callMicChannel() else CallMicChannel.AUTO,
                    echoReference = callEchoReferences[id],
                    context = appContext,
                    genericPath = microphoneGenericPath,
                )
            }
            if (!uplink.start()) {
                microphoneUplinks.remove(id, uplink)
                restoreAudioMode(id)
            }
        } catch (error: Exception) {
            Log.e("xcertplay-usb", "microphone start failed stream=$id", error)
            MicrophoneCaptureStats.reportStartFailure(config, error, onAudioDiagnostic)
            onMicrophoneStopped(id)
        }
    }

    override fun onMicrophoneStopped(id: AudioStreamId) {
        try {
            microphoneUplinks.remove(id)?.close()
        } finally {
            if (id.type == 100) CarCallAudioMode.leave(audioManager, onAudioDiagnostic)
            lastMicrophoneAtMs = SystemClock.elapsedRealtime()
            synchronized(openMicrophoneIds) { openMicrophoneIds.remove(id) }
            restoreAudioMode(id)
            // The uplink ending means the call or voice-clip capture is over, and the music must be
            // back at full level. restoreAudioMode() cannot cover this: it returns immediately when
            // this session never entered communication mode, which is the case for a WeChat clip
            // and for a call the head unit handles itself - the exact "the music stayed quiet after
            // a call, only a reconnect brought it back" report.
            restoreMusicVolume("microphone stopped", ignoreTtl = true)
            audioFocusCoordinator.resetPlaybackVolume("microphone stopped")
        }
    }

    private fun enterCommunicationMode(id: AudioStreamId) {
        val manager = audioManager ?: return
        synchronized(audioModeLock) {
            if (communicationModeStream != null) return
            // Select the HAL communication path before AudioRecord is created.
            savedAudioMode = manager.mode
            savedMusicVolume = runCatching { manager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrNull()
            savedMusicMuted = runCatching { manager.isStreamMute(AudioManager.STREAM_MUSIC) }.getOrDefault(false)
            savedMusicVolumeAtMs = SystemClock.elapsedRealtime()
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            communicationModeStream = id
            Log.i("xcertplay-usb", "audio mode $savedAudioMode -> ${manager.mode} for telephony stream=$id")
            onAudioDiagnostic("Audio: call started, music level snapshot=$savedMusicVolume muted=$savedMusicMuted")
        }
    }

    /**
     * Puts the music level back to what it was before the call. Only the head unit's own stream
     * volume is touched; our per-track duck rides on top of it and is restored by its own logic.
     */
    /**
     * Remembers the media stream level before a call can lower it.
     *
     * Taken when the uplink opens rather than when a mode change is polled: this head unit never
     * moves AudioManager.mode for a call, so the mode-driven snapshot in pollAudioMode() stays
     * null here and nothing could ever be restored.
     */
    private fun snapshotMusicVolume(reason: String) {
        val manager = audioManager ?: return
        val music = runCatching { manager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrNull()
            ?: return
        val muted = runCatching { manager.isStreamMute(AudioManager.STREAM_MUSIC) }.getOrNull() ?: false
        synchronized(audioModeLock) {
            if (savedMusicVolume != null) return
            savedMusicVolume = music
            savedMusicMuted = muted
            savedMusicVolumeAtMs = SystemClock.elapsedRealtime()
            onAudioDiagnostic("Audio: music snapshot=$music ($reason)")
        }
    }

    private fun restoreMusicVolume(reason: String, ignoreTtl: Boolean = false) {
        val manager = audioManager ?: return
        val saved = savedMusicVolume ?: return
        // A mute does not change the level at all, so it has to be checked on its own: a car that
        // mutes the music for a call and forgets to unmute afterwards looks like "the volume never
        // came back" while getStreamVolume reports the old number.
        val muted = runCatching { manager.isStreamMute(AudioManager.STREAM_MUSIC) }.getOrNull()
        if (muted == true && !savedMusicMuted) {
            val unmuted = runCatching {
                manager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
            }.isSuccess
            onAudioDiagnostic("Audio: music stream was muted after the call, unmuted=$unmuted ($reason)")
        }
        savedMusicMuted = false
        val current = runCatching { manager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrNull()
        if (current == null) {
            savedMusicVolume = null
            return
        }
        // Only ever correct a level the head unit lowered. A higher level than the snapshot is the
        // driver's own doing (he raised it during the call), and replaying an old snapshot over it
        // is what made "I turn the volume up and it comes back down" (field report 2026-10-20).
        val stale = !ignoreTtl &&
            SystemClock.elapsedRealtime() - savedMusicVolumeAtMs > MUSIC_SNAPSHOT_TTL_MS
        if (stale || current >= saved) {
            savedMusicVolume = null
            onAudioDiagnostic(
                "Audio: music level kept at $current (snapshot $saved, stale=$stale, $reason)",
            )
            return
        }
        if (current == saved) {
            savedMusicVolume = null
            onAudioDiagnostic("Audio: music level unchanged after the call ($current, $reason)")
            return
        }
        val restored = runCatching {
            manager.setStreamVolume(AudioManager.STREAM_MUSIC, saved, 0)
        }.isSuccess
        savedMusicVolume = null
        onAudioDiagnostic("Audio: music level $current -> $saved restored=$restored ($reason)")
    }

    /**
     * Watches the head unit's audio mode: any non-normal mode is a call, whichever app runs it.
     *
     * The snapshot is taken when the mode leaves normal and the restore runs when it returns, which
     * covers the calls that never touch our streams. Logs on every change, so a report shows what
     * the head unit did to the music level during that call.
     */
    private fun pollAudioMode() {
        val manager = audioManager ?: return
        val mode = runCatching { manager.mode }.getOrNull() ?: return
        if (mode == polledAudioMode) return
        val music = runCatching { manager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrNull()
        val muted = runCatching { manager.isStreamMute(AudioManager.STREAM_MUSIC) }.getOrNull() == true
        val previous = polledAudioMode
        polledAudioMode = mode
        onAudioDiagnostic("Audio: mode $previous -> $mode, music=$music muted=$muted")
        val callStarting = previous == AudioManager.MODE_NORMAL && mode != AudioManager.MODE_NORMAL
        val callEnding = previous != AudioManager.MODE_NORMAL && mode == AudioManager.MODE_NORMAL
        if (callStarting) {
            synchronized(audioModeLock) {
                if (savedMusicVolume == null) {
                    savedMusicVolume = music
                    savedMusicMuted = muted
                    savedMusicVolumeAtMs = SystemClock.elapsedRealtime()
                    onAudioDiagnostic("Audio: call detected (mode=$mode), music snapshot=$music")
                }
            }
        } else if (callEnding) {
            synchronized(audioModeLock) {
                if (communicationModeStream == null) {
                    audioFocusCoordinator.resetPlaybackVolume("call ended (mode poll)")
                    restoreMusicVolume("mode returned to normal")
                }
            }
        }
    }

    private fun restoreAudioMode(id: AudioStreamId?) {
        val manager = audioManager ?: return
        synchronized(audioModeLock) {
            val active = communicationModeStream ?: return
            if (id != null && id != active) return
            communicationModeStream = null
            val target = savedAudioMode
            try {
                manager.mode = target
                Log.i("xcertplay-usb", "audio mode restored to ${manager.mode}")
            } catch (error: RuntimeException) {
                Log.w("xcertplay-usb", "could not restore audio mode $target", error)
                // Some head-unit ROMs refuse the saved mode outright. MODE_NORMAL is always
                // accepted and is what every other path expects; a call that is somehow
                // still up keeps its own mode through the re-assert below.
                runCatching { manager.mode = AudioManager.MODE_NORMAL }
                    .onFailure { Log.w("xcertplay-usb", "could not force MODE_NORMAL either", it) }
            }
            // A head unit can flip the mode back asynchronously: its own call-state callback
            // may land after ours, leaving MODE_IN_COMMUNICATION set with the car's audio
            // routed to the Bluetooth channel after the call ended (field report 2026-10-18).
            // Re-assert once shortly after, but never over a mode that means a call is still
            // active - that would cut the driver's call. The music level is checked in the same
            // pass, because the head unit lowers it on its own schedule as well.
            audioModeHandler.postDelayed({
                synchronized(audioModeLock) {
                    if (communicationModeStream != null) return@synchronized
                    val current = manager.mode
                    if (current == AudioManager.MODE_NORMAL) {
                        audioFocusCoordinator.resetPlaybackVolume("call ended")
                        restoreMusicVolume("after-call")
                        return@synchronized
                    }
                    if (current == AudioManager.MODE_IN_CALL ||
                        current == AudioManager.MODE_IN_COMMUNICATION ||
                        current == AudioManager.MODE_RINGTONE
                    ) {
                        // A call is (still) up: the saved mode predates it, so hands off.
                        return@synchronized
                    }
                    Log.w("xcertplay-usb", "audio mode drifted to $current after a call; re-asserting")
                    runCatching { manager.mode = AudioManager.MODE_NORMAL }
                    audioFocusCoordinator.resetPlaybackVolume("call ended, mode re-asserted")
                    restoreMusicVolume("after-call")
                }
            }, AUDIO_MODE_REASSERT_MS)
            // Second, later pass. Some head units keep MODE_IN_COMMUNICATION for a while after the
            // stream is gone (the driver's "the volume never came back" case) and the first pass
            // deliberately refuses to touch anything while a call may still be up. By this point
            // no stream of ours is running, so the music level is safe to put back whatever the
            // mode says.
            audioModeHandler.postDelayed({
                synchronized(audioModeLock) {
                    if (communicationModeStream != null) return@synchronized
                    audioFocusCoordinator.resetPlaybackVolume("call ended, late pass")
                    restoreMusicVolume("after-call-late")
                }
            }, AUDIO_MODE_LATE_CHECK_MS)
        }
    }

    /**
     * The phone's CarPlay audio-interruption commands, forwarded from the session.
     *
     * iOS sends duckAudio/unduckAudio when one of its own sounds (camera shutter, notification,
     * Siri) should be heard over the accessory's playback, and the accessory is expected to lower
     * its audio for the requested window. Both were ignored, which left the head unit's focus
     * callback as the only thing that ever lowered the music - and when its matching restore never
     * came, the music stayed quiet (field report: a photo ducked the volume and it never returned).
     */
    fun duckMediaFor(durationMs: Long) {
        // Music only. iOS ducks when one of ITS sounds wants to be heard, so the guidance stream
        // must not follow: ducking it as well left the prompts very quiet and the volume keys
        // useless (field 2026-10-21: "the guidance got very low, silent and unadjustable").
        mediaRenderers().forEach { runCatching { it.duckAudioFor(durationMs) } }
    }

    fun unduckMedia() {
        mediaRenderers().forEach { runCatching { it.unduckAudio() } }
    }

    /** Renderers whose channel is music; an unclassified one is left alone on purpose. */
    private fun mediaRenderers(): List<AudioRenderer> =
        audioRenderers.values.filter { it.channel() == AudioChannel.MEDIA }

    fun close() {
        liveSinks.remove(this)
        closedForPoll = true
        audioModeHandler.removeCallbacks(audioModePoll)
        synchronized(videoOwnershipLock) {
            videoClosed = true
            videoDecoders.entries.toList().forEach { (type, decoder) -> retire(type, decoder) }
            synchronized(mirrorLock) {
                mirrorDecoders.values.forEach(VideoDecoder::close)
                mirrorDecoders.clear()
                mirrorSurfaces.clear()
            }
        }
        synchronized(screenStateLock) {
            activeScreenTypes.forEach { screenStreamActiveChanged?.invoke(it, false) }
            activeScreenTypes.clear()
            screenStreamActiveChanged = null
        }
        videoRecoveryHandlers.clear()
        videoDiagnosticHandlers.clear()
        recoveryExecutor.shutdownNow()
        audioRenderers.values.forEach(AudioRenderer::close)
        audioRenderers.clear()
        alertAudioIds.clear()
        telephonyAudioIds.clear()
        val hadMedia = synchronized(mediaAudioTypes) { mediaAudioTypes.isNotEmpty().also { mediaAudioTypes.clear() } }
        if (hadMedia) onMediaAudioChanged(false)
        val hadNavigation = synchronized(navigationIds) { navigationIds.isNotEmpty().also { navigationIds.clear() } }
        if (hadNavigation) {
            abandonNavigationFocus()
            onNavigationGuidanceChanged(false)
        }
        try {
            microphoneUplinks.values.forEach(MicrophoneUplink::close)
        } finally {
            microphoneUplinks.clear()
            synchronized(openMicrophoneIds) { openMicrophoneIds.clear() }
            restoreAudioMode(null)
        }
        // Leaving the session must not leave the car quiet: the head unit may have lowered the
        // music for a call and would keep that level after we are gone.
        abandonNavigationFocus()
        audioFocusCoordinator.resetPlaybackVolume("sink closed")
    }

    private fun videoDecoder(type: Int): VideoDecoder = synchronized(videoOwnershipLock) {
        videoDecoders[type] ?: run {
            // A decoder that replaces a closed one picks up the stream's codec configuration.
            val decoder = newVideoDecoder(type, surfaces[type] ?: defaultSurface, startImmediately = false)
            videoDecoders[type] = decoder
            lastVideoConfig[type]?.let { (codec, data) -> decoder.configure(codec, data) }
            decoder.start()
            decoder
        }
    }

    private fun newVideoDecoder(type: Int, surface: Surface?, statsLabel: String? = null, startImmediately: Boolean = true) = VideoDecoder(
        type,
        surface,
        videoWidth,
        videoHeight,
        preferSoftwareHevcDecoder,
        requestKeyFrame = { requestVideoRecovery(type) },
        report = { videoDiagnosticHandlers[type]?.invoke(it) },
        statsLabel = statsLabel,
        onExit = ::onVideoDecoderExit,
        // Only the main screen goes to the host's SurfaceView; mirrors and the cluster keep their path.
        pacingDelayNanos = if (type == MAIN_SCREEN_TYPE && statsLabel == null) videoPacingDelayMillis * 1_000_000L else 0L,
        operatingRate = videoOperatingRate(type, statsLabel, mainVideoFrameRate),
        vendorLowLatency = vendorLowLatencyDecoder,
        dedicatedOutputThread = vendorLowLatencyDecoder,
        framesAtOnce = type == MAIN_SCREEN_TYPE && statsLabel == null && videoPacingDelayMillis > 0,
        // Keep the experimental MTK mode on the main CarPlay picture only. Mirrors and the
        // cluster have separate timing and must retain their established decoder configuration.
        mtkDecoderTuningEnabled = mtkDecoderTuningEnabled && type == MAIN_SCREEN_TYPE && statsLabel == null,
    ).also { if (startImmediately) it.start() }

    @Synchronized
    private fun audioRenderer(id: AudioStreamId, format: AudioFormat): AudioRenderer {
        val existing = audioRenderers[id]
        if (existing?.format == format) return existing
        existing?.close()
        return AudioRenderer(
            format,
            advancedAudioChannelMapping,
            audioFocusEnabled,
            mediaChannel,
            navigationChannel,
            audioFocusCoordinator,
            navigationStreamType,
            mediaBufferMillis,
            navigationBufferMillis,
            onAudioDiagnostic,
            onNavigationFrame = { onNavigationAudioFrame() },
            onMediaTrackSession = onMediaTrackSession,
            onMediaHeard = onMediaHeard,
            echoReference = { callEchoReferences[id] },
            callBufferMillis = callBufferMillis,
            bufferedAudio = id.type == BufferedAudioStream.STREAM_TYPE,
        ).also { audioRenderers[id] = it }
    }
}

/** CarPlay's main screen stream type. */
private const val MAIN_SCREEN_TYPE = 110

/**
 * An offscreen consumer a parked decoder renders to while its SurfaceView is gone. It drops each image
 * on its own thread, so it keeps draining while the main thread waits on a surface handoff. Only the
 * decoder worker creates and closes it, after the codec no longer renders to it.
 */
internal class ParkingOutput(width: Int, height: Int) {
    private val consumerLock = Any()
    private var closed = false
    private val thread = android.os.HandlerThread("carplay-video-parking").apply { start() }
    private val reader: android.media.ImageReader
    val surface: Surface
    /** The looper the consumer drains on, never the main one. */
    val listenerLooper: android.os.Looper get() = thread.looper

    init {
        try {
            reader = android.media.ImageReader.newInstance(
                width.coerceAtLeast(1), height.coerceAtLeast(1), android.graphics.ImageFormat.PRIVATE, 3,
            )
            reader.setOnImageAvailableListener({ source ->
                synchronized(consumerLock) {
                    if (!closed) source.acquireLatestImage()?.close()
                }
            }, android.os.Handler(thread.looper))
            surface = reader.surface
        } catch (error: Throwable) {
            thread.quitSafely()
            throw error
        }
    }

    fun close() {
        try {
            synchronized(consumerLock) {
                if (!closed) {
                    closed = true
                    reader.close()
                }
            }
        } finally {
            thread.quitSafely()
        }
    }
}

/**
 * The operating rate requested from a stream's decoder, 0 for none: the main screen asks for the frame
 * rate the iPhone is asked for ([frameRate], the frame-rate setting). At 60 fps on my Tang, the Qualcomm
 * decoder's median time from queueing a frame to dequeueing its output was 8.5–9 ms lower with it.
 * Mirrors and the cluster stream keep the format they had.
 */
internal fun videoOperatingRate(type: Int, statsLabel: String?, frameRate: Int): Int =
    if (type == MAIN_SCREEN_TYPE && statsLabel == null && frameRate > 0) frameRate else 0

internal data class DecoderAttempt(
    val codecName: String?,
    val tuned: Boolean,
    val operatingRate: Int = 0,
    val mtkMode: MtkDecoderMode = MtkDecoderMode.NONE,
)

/**
 * Configure attempts in order. Some vendor decoders (e.g. MediaTek c2.mtk.avc.decoder) reject the tuned
 * parameters with BAD_VALUE, so a minimal format and then software follow. An [operatingRate] is tried
 * first on its own, so a decoder that refuses it keeps the tuned format it gets without one. A
 * [lowLatencyDecoder] gets its tuned attempts before the default decoder's.
 */
internal fun videoDecoderAttempts(
    operatingRate: Int,
    softwareDecoder: String?,
    lowLatencyDecoder: String? = null,
    maximumMtkMode: MtkDecoderMode = MtkDecoderMode.NONE,
): List<DecoderAttempt> = buildList {
    if (operatingRate > 0) lowLatencyDecoder?.let { add(DecoderAttempt(it, tuned = true, operatingRate)) }
    lowLatencyDecoder?.let { add(DecoderAttempt(it, tuned = true)) }
    val mtkModes = maximumMtkMode.attempts()
    if (operatingRate > 0) {
        mtkModes.forEach { add(DecoderAttempt(null, tuned = true, operatingRate, it)) }
    }
    mtkModes.forEach { add(DecoderAttempt(null, tuned = true, mtkMode = it)) }
    add(DecoderAttempt(codecName = null, tuned = false))
    softwareDecoder?.let { add(DecoderAttempt(it, tuned = false)) }
}

/**
 * The operating rate to ask for at the next configure: none once a later attempt ([used]) worked after
 * the rate was refused, so the refusal is not paid again; unchanged when every attempt failed.
 */
internal fun nextOperatingRate(requested: Int, used: DecoderAttempt?): Int =
    if (requested > 0 && used != null && used.operatingRate == 0) 0 else requested

/**
 * Qualcomm's vendor parameters that make its decoders output each frame as soon as it is decoded, in
 * decode order: without them c2.qti.avc.decoder released a frame only after about two more had been
 * queued (docs/SMOOTH_WIRELESS.md). Empty for other decoders. CarPlay's screen stream has no B-frames,
 * so decode order is display order.
 */
internal fun vendorLowLatencyKeys(codecName: String): List<String> =
    if (codecName.startsWith("c2.qti.") || codecName.startsWith("OMX.qcom.")) {
        listOf("vendor.qti-ext-dec-low-latency.enable", "vendor.qti-ext-dec-picture-order.enable")
    } else emptyList()

/** One regular decoder of the stream's type, as [lowLatencyDecoderName] sees it. */
internal data class DecoderCandidate(val name: String, val hardware: Boolean, val alias: Boolean, val lowLatency: Boolean)

/**
 * The decoder the main screen tries first with smooth video: the first hardware decoder (not an alias) that
 * advertises the low-latency feature, whose tuned format then asks for low latency. On my Tang this is
 * c2.qti.avc.decoder.low_latency; the default c2.qti.avc.decoder does not advertise the feature.
 */
internal fun lowLatencyDecoderName(candidates: List<DecoderCandidate>): String? =
    candidates.firstOrNull { it.lowLatency && it.hardware && !it.alias }?.name

/** The low-latency decoder to try at the next configure: none once another decoder ([used]) worked after it. */
internal fun nextLowLatencyDecoder(requested: String?, used: DecoderAttempt?): String? =
    if (requested != null && used != null && used.codecName != requested) null else requested

/**
 * Qualcomm's decoder parameter for output in decoding order. Without it my Tang's decoders released a frame
 * only once one or two later frames had been queued. Decoding order is the display order only for a stream
 * without reordered (B) frames; the iPhone's CarPlay H.264 had none. It is set only for the main screen's H.264
 * with smooth video, and only on a decoder that lists the parameter.
 */
internal const val PICTURE_ORDER_PARAMETER = "vendor.qti-ext-dec-picture-order.enable"

/** Serial MediaCodec video decoder: one worker owns configure and frame feeding. */
private class VideoDecoder(
    streamType: Int,
    surface: Surface?,
    private val width: Int,
    private val height: Int,
    private val preferSoftwareHevcDecoder: Boolean,
    private val requestKeyFrame: () -> Unit,
    private val report: (String) -> Unit,
    statsLabel: String? = null,
    pacingDelayNanos: Long = 0L,
    /** Called on the worker as its last step, after it has released its codec. */
    private val onExit: (VideoDecoder) -> Unit = {},
    operatingRate: Int = 0,
    /** Set [vendorLowLatencyKeys] on the tuned configure attempts. */
    private val vendorLowLatency: Boolean = false,
    /**
     * Release decoded frames from a thread that waits on the codec's output, instead of when the worker
     * next comes back from its queue or from feeding: a frame is shown as soon as it is decoded.
     */
    dedicatedOutputThread: Boolean = false,
    /**
     * The main screen with smooth video: for H.264, try a low-latency decoder first ([lowLatencyDecoderName]) and
     * ask decoders that list it for [PICTURE_ORDER_PARAMETER], so each frame leaves the decoder as soon as it can.
     */
    private val framesAtOnce: Boolean = false,
    private val mtkDecoderTuningEnabled: Boolean = false,
) : Closeable {
    private val pacer = FramePacer()
    private val pacingDelay = if (pacingDelayNanos > 0) PacingDelay(pacingDelayNanos) else null
    // Per queued presentation time (decode thread only): when it was queued, and whether it is a paced
    // frame's local time rather than the queue time.
    private val queuedPresentationUs = LongArray(64)
    private val queuedAtNanos = LongArray(64)
    private val queuedPaced = BooleanArray(64)
    // Set on the paced frames queued just before a pause in the iPhone's frames: the decoder releases a
    // frame only once about two more are queued, so they waited for that pause, which no display delay
    // can hide.
    private val queuedBeforePause = BooleanArray(64)
    private val recentPacedSlots = IntArray(PAUSE_HELD_FRAMES) { -1 }
    private var queuedSlot = 0
    // The decoder releases a frame only once later input arrives, so a frame queued before a still-screen
    // gap waits for the next one; such waits are not decode time and are left out of the stats.
    private var lastQueuedNanos = 0L
    private var resumedAtNanos = 0L
    private var lastQueuedLocalNanos = 0L
    private val queue = VideoDecodeQueue()
    @Volatile private var running = true
    @Volatile private var decoder: MediaCodec? = null
    private var outputSurface: Surface? = surface
    private var parking: ParkingOutput? = null
    private var lastConfig: VideoJob.Config? = null
    @Volatile private var renderedFrameLogged = false
    // The operating rate still asked for, dropped for this stream once a decoder refuses it; and the rate
    // the current codec was configured with.
    private var operatingRate = operatingRate
    private var configuredRate = 0
    private var maximumMtkMode = if (mtkDecoderTuningEnabled) {
        MtkDecoderMode.LOW_LATENCY_NO_REORDER
    } else MtkDecoderMode.NONE
    private var configuredMtkMode = MtkDecoderMode.NONE
    private var configuredMtkCodec2LowLatency = false
    // Whether the vendor low-latency parameters were set on the codec being configured.
    private var configuredVendorLowLatency = false
    // Likewise the low-latency decoder, not tried again once another decoder had to take over; and what the
    // codec that tryConfigure started last was given.
    private var lowLatencyDecoderRefused = false
    private var startedLowLatency = false
    private var startedPictureOrder = false
    private var submittedFrameLogged = false
    private var duplicateConfigLogged = false
    private var failureReports = 0
    private val referenceChain = VideoReferenceChain()
    private val backlogRecovery = VideoBacklogRecovery()
    private var lastKeyFrameRequestNs = 0L
    // The main screen keeps the historical log format; other screens are labelled.
    private val stats = VideoStats(statsLabel ?: if (streamType == MAIN_SCREEN_TYPE) "" else " stream=$streamType")
    // Running totals for the live FPS counter, read from the UI thread.
    private val liveReceived = AtomicLong()
    private val liveRendered = AtomicLong()
    private val liveDecodeNanos = AtomicLong()
    private val liveDecodeSamples = AtomicLong()

    fun liveCounters() = LiveVideoCounters(
        received = liveReceived.get(),
        rendered = liveRendered.get(),
        decodeNanos = liveDecodeNanos.get(),
        decodeSamples = liveDecodeSamples.get(),
    )
    private val thread = Thread(::run, "carplay-video").apply { isDaemon = true }
    private val outputThread = if (dedicatedOutputThread) {
        Thread(::runOutput, "carplay-video-output").apply { isDaemon = true }
    } else null
    // Guards the codec handoff between the worker and the output thread: [decoder] changes, [outputSurface]
    // and [parking] changes, the per-frame bookkeeping, and the output thread's handling of one buffer.
    // The output thread waits inside dequeueOutputBuffer without it.
    private val outputLock = Object()
    // The codec the output thread is waiting on; the worker waits for it to return before releasing that codec.
    private var dequeuing: MediaCodec? = null
    // A failure on the output thread, handled by the worker as if its own job had failed.
    @Volatile private var outputFailure: Exception? = null

    fun start() {
        thread.start()
        outputThread?.start()
    }

    fun configure(codec: VideoCodec, codecData: ByteArray) {
        queue.offer(VideoJob.Config(codec, codecData))
    }

    fun submit(nalus: ByteArray, senderNanos: Long = 0L, arrivalNanos: Long = 0L) {
        stats.onReceived(nalus.size)
        liveReceived.incrementAndGet()
        // Pacing runs on the worker, in queue order: callbacks of a replaced stream may still deliver here.
        queue.offer(VideoJob.Frame(nalus, senderNanos = senderNanos, arrivalNanos = arrivalNanos))
    }

    fun setSurface(surface: Surface?) {
        queue.offer(VideoJob.SurfaceChanged(surface))
    }

    /** Asks the worker to stop rendering to [surface], parking the codec when [park]. */
    fun requestDetach(surface: Surface, park: Boolean): SurfaceDetachRequest {
        check(Thread.currentThread() !== thread) { "detach from the decoder worker" }
        return SurfaceDetachRequest(surface, park).also { queue.offer(VideoJob.DetachSurface(it)) }
    }

    /** True once [request] is confirmed or the worker has exited; false when [deadlineNanos] passed first. */
    fun awaitDetach(request: SurfaceDetachRequest, deadlineNanos: Long): Boolean =
        request.await(deadlineNanos - System.nanoTime(), workerAlive = thread::isAlive)

    /** True once the worker has exited, so its codec is released. */
    val exited: Boolean get() = !thread.isAlive

    /**
     * After [close], waits until [deadlineNanos] for the worker to release its codec and exit. An
     * interrupt does not end the wait early; it is restored before returning.
     */
    fun awaitExitUntil(deadlineNanos: Long): Boolean {
        var interrupted = false
        try {
            while (thread.isAlive) {
                val leftMillis = (deadlineNanos - System.nanoTime()) / 1_000_000L
                if (leftMillis <= 0) break
                try { thread.join(leftMillis) } catch (_: InterruptedException) { interrupted = true }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
        return !thread.isAlive
    }

    fun refreshPicture() {
        queue.offer(VideoJob.RefreshPicture)
    }

    override fun close() {
        running = false
        thread.interrupt()
    }

    private fun run() {
        try {
            while (running) {
                val job = queue.poll(5)
                outputFailure?.let { failure ->
                    outputFailure = null
                    onJobFailure("output", failure)
                }
                try {
                    when (job) {
                        is VideoJob.Config -> configureDecoder(job)
                        is VideoJob.Frame -> {
                            val backlog = queue.backlogAfterCurrent()
                            val overloaded = !referenceChain.needsKeyFrame && backlogRecovery.observe(
                                System.nanoTime(), job.receivedNs,
                                backlog.pendingFrames, backlog.newestPendingReceivedNs,
                            )
                            if (overloaded) {
                                recover("video backlog kept growing or exceeded hard limit")
                            } else feed(job.nalus, job.receivedNs, localTimeOf(job))
                        }
                        is VideoJob.SurfaceChanged -> changeSurface(job.surface)
                        is VideoJob.DetachSurface -> detach(job.request)
                        // Once per new surface, so it skips the rate limit an earlier request may still hold.
                        is VideoJob.RefreshPicture -> if (decoder != null) {
                            lastKeyFrameRequestNs = System.nanoTime()
                            requestKeyFrame()
                        }
                        is VideoJob.Resync -> recover("video queue overflow")
                        null -> Unit
                    }
                    if (outputThread == null) decoder?.let(::drainOutput)
                    stats.logIfDue()?.let(report)
                    if (referenceChain.needsKeyFrame && lastConfig != null && outputSurface != null) requestKeyFrameIfDue()
                } catch (error: Exception) {
                    onJobFailure(job?.javaClass?.simpleName ?: "drain", error)
                } catch (error: LinkageError) {
                    if (running) reportFailure("stage=${job?.javaClass?.simpleName ?: "drain"}", error)
                    throw error
                }
            }
        } catch (_: InterruptedException) {
            // Worker shut down.
        } finally {
            running = false
            releaseDecoder()
            outputThread?.let { output ->
                output.interrupt()
                joinUninterruptibly(output, OUTPUT_EXIT_WAIT_MS)
            }
            // The codec is gone, so nothing renders to any surface or to the parking consumer any more.
            parking?.close()
            parking = null
            queue.drain().forEach { (it as? VideoJob.DetachSurface)?.request?.complete(DetachOutcome.RELEASED) }
            runCatching { onExit(this) }
        }
    }

    private fun onJobFailure(stage: String, error: Exception) {
        if (running) Log.e(TAG, "video decoder job failed: $stage", error)
        if (running) reportFailure("stage=$stage", error)
        // MTK vendor failures may surface as CodecException or the broader IllegalStateException.
        // Retire the active experimental mode before recreating the decoder.
        if (error is IllegalStateException) {
            dropMtkTuning("codec failed during $stage")
            dropMtkCodec2LowLatency("codec failed during $stage")
        }
        // A codec can accept the rate and still fail once it runs (start errors may surface on
        // later calls): one that failed before its first frame with it is not given it again.
        if (configuredRate > 0 && !renderedFrameLogged && error is MediaCodec.CodecException) {
            dropOperatingRate("codec failed before its first frame")
        }
        releaseDecoder()
        queue.discardCurrentChain()
        referenceChain.reset()
        requestKeyFrameIfDue()
    }

    /** The output thread: waits on the current codec's output and releases each frame as it comes. */
    private fun runOutput() {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
        val info = MediaCodec.BufferInfo()
        while (running) {
            val codec = synchronized(outputLock) {
                val current = decoder
                if (current == null || outputFailure != null) {
                    try { outputLock.wait(OUTPUT_IDLE_WAIT_MS) } catch (_: InterruptedException) { return }
                    null
                } else {
                    dequeuing = current
                    current
                }
            } ?: continue
            var index = MediaCodec.INFO_TRY_AGAIN_LATER
            var failure: Exception? = null
            try {
                index = codec.dequeueOutputBuffer(info, OUTPUT_TIMEOUT_US)
            } catch (error: Exception) {
                failure = error
            }
            synchronized(outputLock) {
                dequeuing = null
                outputLock.notifyAll()
                // A codec the worker released or replaced meanwhile has no buffers left to hand out.
                if (decoder === codec) {
                    try {
                        if (failure != null) throw failure
                        handleOutput(codec, index, info)
                    } catch (error: Exception) {
                        if (running) outputFailure = error
                    }
                }
            }
        }
    }

    private fun configureDecoder(config: VideoJob.Config) {
        val previous = lastConfig
        if (
            decoder != null &&
            previous?.codec == config.codec &&
            previous.codecData.contentEquals(config.codecData)
        ) {
            if (!duplicateConfigLogged) {
                duplicateConfigLogged = true
                Log.i(TAG, "video decoder config unchanged; keeping existing decoder")
            }
            return
        }
        lastConfig = config
        duplicateConfigLogged = false
        releaseDecoder()
        referenceChain.reset()
        val surface = outputSurface ?: return
        val codec = config.codec
        val codecData = config.codecData
        val mime = if (codec == VideoCodec.H265) MediaFormat.MIMETYPE_VIDEO_HEVC
        else MediaFormat.MIMETYPE_VIDEO_AVC
        val csd = if (codec == VideoCodec.H265) {
            MediaCodecSupport.hevcCodecSpecificData(codecData).takeIf { it.isNotEmpty() }
                ?.let { listOf(it) } ?: emptyList()
        } else {
            val (sps, pps) = MediaCodecSupport.avcParameterSets(codecData)
            listOfNotNull(
                sps.takeIf { it.isNotEmpty() }?.let { START_CODE + it },
                pps.takeIf { it.isNotEmpty() }?.let { START_CODE + it },
            )
        }
        val requestedRate = operatingRate
        val atOnce = framesAtOnce && codec == VideoCodec.H264
        val requestedMtkCodec2 = if (mtkDecoderTuningEnabled && !lowLatencyDecoderRefused) {
            MtkDecoderTuning.codec2LowLatencyDecoderName(mime)
        } else null
        val requestedLowLatency = requestedMtkCodec2
            ?: if (atOnce && !lowLatencyDecoderRefused) findLowLatencyDecoder(mime) else null
        val requestedMtkMode = if (mtkDecoderTuningEnabled &&
            MtkDecoderTuning.legacyAcodecDecoderName(mime) != null) maximumMtkMode else MtkDecoderMode.NONE
        var configured: ConfiguredVideoDecoder? = null
        var used: DecoderAttempt? = null
        for (attempt in videoDecoderAttempts(
            requestedRate,
            softwareDecoderName(mime),
            requestedLowLatency,
            requestedMtkMode,
        )) {
            configured = tryConfigure(mime, csd, surface, attempt, atOnce)
            if (configured != null) { used = attempt; break }
        }
        if (configured == null) {
            queue.discardCurrentChain()
            report("decoder configuration failed mime=$mime size=${width}x$height")
        }
        if (nextOperatingRate(requestedRate, used) != requestedRate) dropOperatingRate("refused at configure")
        if (nextLowLatencyDecoder(requestedLowLatency, used) != requestedLowLatency) {
            report("low-latency decoder $requestedLowLatency dropped: refused at configure")
            lowLatencyDecoderRefused = true
        }
        renderedFrameLogged = false
        submittedFrameLogged = false
        synchronized(outputLock) {
            decoder = configured?.codec
            outputLock.notifyAll()
        }
        configuredRate = used?.operatingRate ?: 0
        configuredMtkMode = configured?.mtkMode ?: MtkDecoderMode.NONE
        configuredMtkCodec2LowLatency = configured != null && requestedMtkCodec2 != null &&
            configured.codecName.equals(requestedMtkCodec2, ignoreCase = true)
        if (configured != null && MtkDecoderTuning.supportsLegacyAcodecKeys(configured.codecName) &&
            configuredMtkMode.ordinal < requestedMtkMode.ordinal) {
            report("MTK decoder tuning fell back at configure from=${requestedMtkMode.diagnosticName} " +
                "to=${configuredMtkMode.diagnosticName}")
            maximumMtkMode = configuredMtkMode
        }
        if (configured != null) {
            val rate = if (requestedRate > 0) " operatingRate=$configuredRate" else ""
            val lowLatency = if (vendorLowLatency) " vendorLowLatency=$configuredVendorLowLatency" else ""
            val output = if (outputThread != null) " outputThread=true" else ""
            val atOnceReport = if (atOnce) " lowLatency=$startedLowLatency pictureOrder=$startedPictureOrder" else ""
            val mtk = when {
                configuredMtkCodec2LowLatency -> " mtkTuning=codec2-low-latency"
                MtkDecoderTuning.isDecoderName(configured.codecName) ->
                    " mtkTuning=${configuredMtkMode.diagnosticName}"
                else -> ""
            }
            report("decoder=${configured.codecName} mime=$mime size=${width}x$height" +
                "$rate$lowLatency$output$atOnceReport$mtk")
            Log.i(
                TAG,
                "video decoder configured name=${configured.codecName} mime=$mime size=${width}x$height$mtk",
            )
        }
    }

    private fun dropOperatingRate(reason: String) {
        report("operating rate $operatingRate dropped: $reason")
        operatingRate = 0
    }

    private fun dropMtkTuning(reason: String) {
        val previous = configuredMtkMode
        if (previous == MtkDecoderMode.NONE) return
        val fallback = previous.fallback()
        if (fallback.ordinal < maximumMtkMode.ordinal) maximumMtkMode = fallback
        report("MTK decoder tuning ${previous.diagnosticName} dropped: $reason; " +
            "next=${fallback.diagnosticName}")
    }

    private fun dropMtkCodec2LowLatency(reason: String) {
        if (!configuredMtkCodec2LowLatency) return
        configuredMtkCodec2LowLatency = false
        lowLatencyDecoderRefused = true
        report("MTK Codec2 low-latency decoder dropped: $reason; next=default")
    }

    private fun buildFormat(
        mime: String,
        csd: List<ByteArray>,
        attempt: DecoderAttempt,
        mtkMode: MtkDecoderMode,
    ): MediaFormat =
        MediaFormat.createVideoFormat(mime, width, height).apply {
            if (attempt.tuned) {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                if (attempt.operatingRate > 0) setInteger(MediaFormat.KEY_OPERATING_RATE, attempt.operatingRate)
            }
            mtkMode.formatKeys().forEach { setInteger(it, 1) }
            csd.forEachIndexed { index, bytes -> setByteBuffer("csd-$index", ByteBuffer.wrap(bytes)) }
        }

    private data class ConfiguredVideoDecoder(
        val codec: MediaCodec,
        val codecName: String,
        val mtkMode: MtkDecoderMode,
    )

    private fun tryConfigure(
        mime: String,
        csd: List<ByteArray>,
        surface: Surface,
        attempt: DecoderAttempt,
        /** Ask for [PICTURE_ORDER_PARAMETER] when the decoder lists it ([framesAtOnce], H.264). */
        atOnce: Boolean = false,
    ): ConfiguredVideoDecoder? {
        var candidate: MediaCodec? = null
        var mtkMode = MtkDecoderMode.NONE
        var codecName = attempt.codecName ?: "default"
        var phase = "create"
        var phaseStartNs = System.nanoTime()
        val startedNs = phaseStartNs
        return try {
            val codec = attempt.codecName?.let { MediaCodec.createByCodecName(it) } ?: createDecoder(mime)
            candidate = codec
            val createdName = runCatching { codec.name }.getOrNull().orEmpty()
            codecName = createdName.ifEmpty { codecName }
            mtkMode = appliedMtkDecoderMode(attempt.mtkMode, createdName)
            val format = buildFormat(mime, csd, attempt, mtkMode)
            phase = "configure"
            phaseStartNs = System.nanoTime()
            val lowLatency = attempt.tuned && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                codec.codecInfo.getCapabilitiesForType(mime).isFeatureSupported("low-latency")
            if (lowLatency) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            val vendorKeys = if (attempt.tuned && vendorLowLatency) vendorLowLatencyKeys(codec.name.orEmpty()) else emptyList()
            vendorKeys.forEach { format.setInteger(it, 1) }
            configuredVendorLowLatency = vendorKeys.isNotEmpty()
            val pictureOrder = attempt.tuned && atOnce && listsPictureOrder(codec)
            if (pictureOrder) format.setInteger(PICTURE_ORDER_PARAMETER, 1)
            codec.configure(format, surface, null, 0)
            phase = "start"
            phaseStartNs = System.nanoTime()
            codec.start()
            startedLowLatency = lowLatency
            startedPictureOrder = pictureOrder
            val configuredName = runCatching { codec.name }.getOrNull().orEmpty()
                .ifEmpty { createdName }
                .ifEmpty { attempt.codecName ?: "default" }
            ConfiguredVideoDecoder(codec, configuredName, mtkMode)
        } catch (error: Exception) {
            val phaseMs = (System.nanoTime() - phaseStartNs) / 1_000_000
            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000
            runCatching { candidate?.release() }.onFailure {
                Log.w(TAG, "video decoder candidate release failed name=$codecName", it)
            }
            reportFailure("stage=configure phase=$phase phaseMs=$phaseMs elapsedMs=$elapsedMs " +
                "tuned=${attempt.tuned} operatingRate=${attempt.operatingRate} " +
                "mtkTuning=${mtkMode.diagnosticName} mime=$mime", error)
            Log.w(
                TAG,
                "video decoder configure failed name=$codecName phase=$phase phaseMs=$phaseMs elapsedMs=$elapsedMs " +
                    "tuned=${attempt.tuned} operatingRate=${attempt.operatingRate} " +
                    "mtkTuning=${mtkMode.diagnosticName} mime=$mime size=${width}x$height",
                error,
            )
            null
        }
    }

    /** Android 11 added the low-latency feature; aliases and software-only flags exist from Android 10. */
    private fun findLowLatencyDecoder(mime: String): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            lowLatencyDecoderName(MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { !it.isEncoder && mime in it.supportedTypes }
                .map { info ->
                    DecoderCandidate(
                        name = info.name,
                        hardware = info.isHardwareAccelerated,
                        alias = info.isAlias,
                        lowLatency = info.getCapabilitiesForType(mime).isFeatureSupported("low-latency"),
                    )
                })
        }.getOrNull()
    }

    /** Android 12 lets a codec list its vendor parameters. */
    private fun listsPictureOrder(codec: MediaCodec): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { PICTURE_ORDER_PARAMETER in codec.supportedVendorParameters }.getOrDefault(false)

    private fun softwareDecoderName(mime: String): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull {
            !it.isEncoder && it.isSoftwareOnly && mime in it.supportedTypes
        }?.name
    }

    private fun createDecoder(mime: String): MediaCodec {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            mime == MediaFormat.MIMETYPE_VIDEO_HEVC &&
            preferSoftwareHevcDecoder
        ) {
            val software = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull {
                !it.isEncoder && it.isSoftwareOnly && mime in it.supportedTypes
            }
            if (software != null) {
                try {
                    return MediaCodec.createByCodecName(software.name)
                } catch (error: Exception) {
                    Log.w(TAG, "software HEVC decoder unavailable name=${software.name}", error)
                }
            }
        }
        return MediaCodec.createDecoderByType(mime)
    }

    private fun localTimeOf(frame: VideoJob.Frame): Long =
        if (pacingDelay != null && frame.senderNanos > 0 && frame.arrivalNanos > 0) {
            pacer.localTime(frame.senderNanos, frame.arrivalNanos)
        } else 0L

    /** Completes [request] once the codec no longer renders to its surface, whatever happens here. */
    private fun detach(request: SurfaceDetachRequest): Unit = synchronized(outputLock) {
        var outcome = DetachOutcome.RELEASED
        try {
            outcome = detachAction(outputSurface, request.surface, request.park, decoder != null)
            when (outcome) {
                DetachOutcome.NOT_RENDERING -> Unit
                DetachOutcome.PARKED -> {
                    val consumer = parking ?: ParkingOutput(width, height).also { parking = it }
                    try {
                        checkNotNull(decoder).setOutputSurface(consumer.surface)
                        outputSurface = consumer.surface
                        Log.i(TAG, "video decoder parked off screen")
                    } catch (error: Exception) {
                        Log.w(TAG, "video decoder could not park; releasing it", error)
                        outcome = DetachOutcome.RELEASED
                        outputSurface = null
                        releaseDecoder()
                    }
                }
                DetachOutcome.RELEASED -> {
                    outputSurface = null
                    releaseDecoder()
                    Log.i(TAG, "video decoder detached from surface")
                }
            }
        } catch (error: Exception) {
            outcome = DetachOutcome.RELEASED
            outputSurface = null
            releaseDecoder()
            throw error
        } finally {
            request.complete(outcome)
        }
    }

    private fun changeSurface(surface: Surface?): Unit = synchronized(outputLock) {
        if (outputSurface === surface) return
        outputSurface = surface
        if (surface == null) {
            releaseDecoder()
            queue.discardCurrentChain()
            Log.i(TAG, "video decoder detached from surface")
            return
        }
        val codec = decoder
        if (codec != null) {
            try {
                codec.setOutputSurface(surface)
                Log.i(TAG, "video decoder output surface updated")
                return
            } catch (error: Exception) {
                Log.w(TAG, "video decoder output surface update failed; reconfiguring", error)
            }
        }
        releaseDecoder()
        queue.discardCurrentChain()
        referenceChain.reset()
        lastConfig?.let(::configureDecoder)
    }

    private fun feed(nalus: ByteArray, receivedNs: Long, presentNs: Long = 0L) {
        val annexB = MediaCodecSupport.toAnnexB(nalus)
        val config = lastConfig ?: return
        if (outputSurface == null) return
        if (annexB.isEmpty()) { recover("invalid video access unit"); return }
        if (!referenceChain.accepts(annexB, config.codec)) {
            requestKeyFrameIfDue()
            return
        }
        if (decoder == null) configureDecoder(config)
        val codec = decoder ?: return
        // A slow rebuild must not immediately restart on its obsolete triggering IDR.
        if (referenceChain.needsKeyFrame && VideoRecoveryFrameAge.isObsolete(
                System.nanoTime(), receivedNs, queue.backlogAfterCurrent(),
            )) {
            queue.discardCurrentChain()
            backlogRecovery.reset()
            requestKeyFrameIfDue()
            return
        }
        if (!submittedFrameLogged) {
            submittedFrameLogged = true
            Log.i(
                TAG,
                "video decoder first input avcc=${nalus.size} annexB=${annexB.size}",
            )
        }
        val index = DecoderInputPump.acquire(
            running = { running }, drain = { if (outputThread == null) drainOutput(codec) },
            dequeue = { codec.dequeueInputBuffer(INPUT_TIMEOUT_US) },
        )
        if (index < 0) {
            dropMtkTuning("video decoder input stalled")
            dropMtkCodec2LowLatency("video decoder input stalled")
            recover("video decoder input stalled")
            return
        }
        val input = checkNotNull(codec.getInputBuffer(index)) { "Decoder input buffer unavailable" }
        input.clear()
        if (annexB.size <= input.remaining()) {
            input.put(annexB)
            // A paced frame carries its local time; MediaCodec returns it with the decoded output.
            val presentationUs = if (presentNs > 0) presentNs / 1000 else System.nanoTime() / 1000
            // Recorded before queueing: the output thread may dequeue the frame as soon as it is queued.
            synchronized(outputLock) {
                val queuedNow = System.nanoTime()
                if (lastQueuedNanos != 0L && queuedNow - lastQueuedNanos > STILL_GAP_NS) resumedAtNanos = queuedNow
                lastQueuedNanos = queuedNow
                queuedPresentationUs[queuedSlot] = presentationUs
                queuedAtNanos[queuedSlot] = queuedNow
                queuedPaced[queuedSlot] = presentNs > 0
                queuedBeforePause[queuedSlot] = false
                if (presentNs > 0) {
                    // A gap between consecutive iPhone frame times, not a decoder backlog, marks a pause.
                    if (lastQueuedLocalNanos != 0L && presentNs - lastQueuedLocalNanos > SENDER_PAUSE_NS) {
                        recentPacedSlots.forEach { if (it >= 0) queuedBeforePause[it] = true }
                    }
                    lastQueuedLocalNanos = presentNs
                    recentPacedSlots.copyInto(recentPacedSlots, 1, 0, PAUSE_HELD_FRAMES - 1)
                    recentPacedSlots[0] = queuedSlot
                }
                queuedSlot = (queuedSlot + 1) % queuedPresentationUs.size
            }
            codec.queueInputBuffer(index, 0, annexB.size, presentationUs, 0)
            referenceChain.onQueued()
        } else {
            recover("video frame exceeded codec input capacity")
            return
        }
        if (outputThread == null) drainOutput(codec)
    }

    private fun recover(reason: String) {
        Log.w(TAG, "Video recovery: $reason; waiting for keyframe")
        stats.onRecovery()
        report("recovery: $reason; waiting for keyframe")
        // Recreate with codec-specific data: flush can discard CSD before the first output.
        releaseDecoder()
        queue.discardCurrentChain()
        referenceChain.reset()
        requestKeyFrameIfDue()
    }

    private fun requestKeyFrameIfDue() {
        val now = System.nanoTime()
        if (lastKeyFrameRequestNs != 0L && now - lastKeyFrameRequestNs < 1_000_000_000L) return
        lastKeyFrameRequestNs = now
        requestKeyFrame()
    }

    private fun queuedSlotOf(presentationUs: Long): Int =
        queuedPresentationUs.indices.firstOrNull { queuedPresentationUs[it] == presentationUs } ?: -1

    private fun drainOutput(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            if (!handleOutput(codec, codec.dequeueOutputBuffer(info, 0), info)) return
        }
    }

    /** Handles one dequeueOutputBuffer result; false when there is nothing more to drain for now. */
    private fun handleOutput(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo): Boolean {
        when {
            index == MediaCodec.INFO_TRY_AGAIN_LATER -> return false
            index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> logOutputFormat(codec.outputFormat)
            index >= 0 -> {
                val render = outputSurface != null
                // Parked output goes to the offscreen consumer: it keeps the codec's state, but it is
                // not shown, so it is neither paced nor counted.
                val shown = render && outputSurface !== parking?.surface
                val now = System.nanoTime()
                val slot = queuedSlotOf(info.presentationTimeUs)
                val queued = if (slot >= 0) queuedAtNanos[slot] else 0L
                val heldOverGap = queued in 1 until resumedAtNanos
                if (queued > 0 && !heldOverGap) {
                    stats.onDecodeLatency(now - queued)
                    liveDecodeNanos.addAndGet(now - queued)
                    liveDecodeSamples.incrementAndGet()
                }
                val delay = pacingDelay
                val paced = shown && delay != null && slot >= 0 && queuedPaced[slot]
                val localNs = info.presentationTimeUs * 1000
                val pauseHeld = paced && queuedBeforePause[slot]
                val targetNs = if (paced && delay != null) {
                    if (!heldOverGap && !pauseHeld) delay.onFrame(now - localNs)
                    stats.onPacingDelay(delay.nanos)
                    localNs + delay.nanos
                } else 0L
                if (targetNs - now in 1..MAX_PACING_AHEAD_NS) {
                    codec.releaseOutputBuffer(index, targetNs)
                } else {
                    if (shown && delay != null && !heldOverGap && !pauseHeld) stats.onLate()
                    codec.releaseOutputBuffer(index, render)
                }
                if (shown) {
                    stats.onRendered()
                    liveRendered.incrementAndGet()
                }
                if (shown && !renderedFrameLogged) {
                    renderedFrameLogged = true
                    report("first frame rendered")
                    Log.i(TAG, "video decoder rendered first frame bytes=${info.size}")
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return false
            }
            else -> return false
        }
        return true
    }

    private fun logOutputFormat(format: MediaFormat) {
        report("output format requested=${width}x${height} " +
            "coded=${format.intOrNull(MediaFormat.KEY_WIDTH)}x${format.intOrNull(MediaFormat.KEY_HEIGHT)} " +
            "crop=${format.intOrNull("crop-left")},${format.intOrNull("crop-top")}," +
            "${format.intOrNull("crop-right")},${format.intOrNull("crop-bottom")} " +
            "stride=${format.intOrNull(MediaFormat.KEY_STRIDE)} slice=${format.intOrNull(MediaFormat.KEY_SLICE_HEIGHT)} " +
            "color=${format.intOrNull(MediaFormat.KEY_COLOR_STANDARD)}/${format.intOrNull(MediaFormat.KEY_COLOR_RANGE)}/${format.intOrNull(MediaFormat.KEY_COLOR_TRANSFER)}")
        Log.i(
            TAG,
            "video decoder output format " +
                "size=${format.intOrNull(MediaFormat.KEY_WIDTH)}x" +
                "${format.intOrNull(MediaFormat.KEY_HEIGHT)} " +
                "stride=${format.intOrNull(MediaFormat.KEY_STRIDE)} " +
                "slice=${format.intOrNull(MediaFormat.KEY_SLICE_HEIGHT)} " +
                "standard=${format.intOrNull(MediaFormat.KEY_COLOR_STANDARD)} " +
                "range=${format.intOrNull(MediaFormat.KEY_COLOR_RANGE)} " +
                "transfer=${format.intOrNull(MediaFormat.KEY_COLOR_TRANSFER)}",
        )
    }

    private fun reportFailure(context: String, error: Throwable) {
        // A bad decoder can fail again on every frame; exported detail stays bounded per worker.
        if (failureReports >= 8) return
        failureReports++
        runCatching { report("decoder failed api=${Build.VERSION.SDK_INT} $context " +
            MediaFailureSummary.describe(error)) }
    }

    // Worker only; [outputLock] orders it against the output thread.
    private fun releaseDecoder() {
        backlogRecovery.reset()
        val codec: MediaCodec?
        synchronized(outputLock) {
            codec = decoder
            decoder = null
            // The output thread returns from dequeueOutputBuffer within its timeout and then sees no codec.
            awaitNotDequeuing(codec)
        }
        configuredRate = 0
        configuredMtkMode = MtkDecoderMode.NONE
        configuredMtkCodec2LowLatency = false
        if (codec != null) {
            try {
                codec.stop()
            } catch (_: Exception) {
                // Best effort.
            }
            try {
                codec.release()
            } catch (_: Exception) {
                // Best effort.
            }
        }
    }

    /** Waits, holding [outputLock], until the output thread no longer waits on [codec]; keeps an interrupt. */
    private fun awaitNotDequeuing(codec: MediaCodec?) {
        if (codec == null) return
        var interrupted = false
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(OUTPUT_EXIT_WAIT_MS)
        while (dequeuing === codec) {
            val leftMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (leftMillis <= 0) break
            try { outputLock.wait(leftMillis) } catch (_: InterruptedException) { interrupted = true }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun joinUninterruptibly(thread: Thread, timeoutMillis: Long) {
        var interrupted = false
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (thread.isAlive) {
            val leftMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (leftMillis <= 0) break
            try { thread.join(leftMillis) } catch (_: InterruptedException) { interrupted = true }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val MAX_INPUT_SIZE = 8 * 1024 * 1024
        // The output thread's wait for a decoded frame; a release waits at most this long for it to return.
        const val OUTPUT_TIMEOUT_US = 10_000L
        const val OUTPUT_IDLE_WAIT_MS = 10L
        const val OUTPUT_EXIT_WAIT_MS = 500L
        const val INPUT_TIMEOUT_US = 10_000L
        // A paced frame more than this ahead is treated as a bad mapping and shown at once.
        const val MAX_PACING_AHEAD_NS = 1_000_000_000L
        // Longer input gaps are a still screen, not decoding work.
        const val STILL_GAP_NS = 500_000_000L
        // Consecutive frames this far apart in iPhone time are a pause in its frames: about four frame
        // intervals at 30 fps.
        const val SENDER_PAUSE_NS = 120_000_000L
        // Frames before a pause that wait for it: the decoder holds about two, sometimes three.
        const val PAUSE_HELD_FRAMES = 3
        val START_CODE = byteArrayOf(0x00, 0x00, 0x00, 0x01)
    }
}

/** Use the existing hard backlog age only when a newer frame remains in this control segment. */
internal object VideoRecoveryFrameAge {
    fun isObsolete(nowNs: Long, receivedNs: Long, backlog: VideoDecodeQueue.Backlog): Boolean =
        nowNs >= receivedNs && nowNs - receivedNs >= 1_500_000_000L &&
            backlog.pendingFrames > 0 && backlog.newestPendingReceivedNs?.let {
                it <= nowNs && it - receivedNs >= 100_000_000L
            } == true
}

private fun MediaFormat.intOrNull(key: String): Int? =
    if (!containsKey(key)) {
        null
    } else {
        try {
            getInteger(key)
        } catch (_: Exception) {
            null
        }
    }

/** Decodes AAC-LC/Opus to PCM and plays it, or plays wired LPCM directly. */
private class AudioRenderer(
    val format: AudioFormat,
    private val advancedAudioChannelMapping: Boolean,
    private val audioFocusEnabled: Boolean,
    private val mediaChannel: Int,
    private val navigationChannel: Int,
    private val audioFocusCoordinator: AudioFocusCoordinator,    private val navigationStreamType: Int,
    private val mediaBufferMillis: Int,
    private val navigationBufferMillis: Int,
    private val report: (String) -> Unit,
    private val onNavigationFrame: () -> Unit = {},
    /** Music AudioTrack session id for the car's rhythm; null on the navigation/other channels. */
    private val onMediaTrackSession: ((Int) -> Unit)? = null,
    /** Called once when the music head starts moving again after a stall. */
    private val onMediaHeard: (() -> Unit)? = null,
    /** Far-end call audio as the speaker plays it, for the microphone's echo canceller. */
    private val echoReference: () -> EchoReference? = { null },
    private val callBufferMillis: Int = 0,
    /** Type 103 streams pace themselves and must not also be trimmed or lag-dropped here. */
    private val bufferedAudio: Boolean = false,
) : Closeable {
    private data class AudioPacket(val rtp: ByteArray, val sample: Int)

    private var trackAttributes: AudioAttributes? = null
    private var mappedChannel: AudioChannel? = null
    /** RTP sample of the first decoded output frame, for the feedback position. */
    @Volatile private var firstRtpSample: Int? = null

    fun setFirstSample(sample: Int) {
        firstRtpSample = sample
    }

    /**
     * The RTP sample that is leaving the speaker now: playbackHeadPosition counts output
     * frames since play(), and the first output frame maps to [firstRtpSample]. While the
     * track is still prebuffering the head is 0, which correctly keeps the feedback at the
     * stream's start instead of reporting audio the driver cannot hear yet.
     */
    fun playedRtpSample(): Int? {
        val first = firstRtpSample ?: return null
        val track = track ?: return null
        val headFrames = track.playbackHeadPosition.toLong() and 0xffff_ffffL
        val speed = (clockTrim?.rate ?: format.sampleRate).toDouble() / format.sampleRate
        val rtpFrames = headFrames * speed * format.rtpClockRate / format.sampleRate
        return ((first.toLong() + rtpFrames.toLong()) and 0xffff_ffffL).toInt()
    }
    /** The channel this renderer plays, for callers that must treat the streams differently. */
    fun channel(): AudioChannel? = mappedChannel

    private val queue = LinkedBlockingQueue<AudioPacket>(MAX_QUEUED_PACKETS)
    /** Music with sustained decoder backpressure must not keep playing minutes-old packets. */
    private val mediaLagGuard = if (!bufferedAudio && format.audioType == "media") {
        MediaPacketLagGuard(format.rtpClockRate, mediaBufferMillis)
    } else {
        null
    }
    @Volatile private var newestRtpSample = 0
    private var lastQueuedSample: Int? = null
    private var lagRecoveryReports = 0
    private var redundancyReports = 0
    @Volatile private var running = true
    @Volatile private var started = false
    private var codec: MediaCodec? = null
    private var track: AudioTrack? = null
    /** Playback head seen last, when it last moved, and whether it has since stopped moving. */
    private var lastHeadPosition = -1
    private var lastHeadMovedAt = 0L
    private var mediaStalled = false
    /** Two seconds without the head moving means the route went elsewhere, not a buffer gap. */
    private val audibleStallMillis = 2_000L
    private var pcm = ByteArray(64 * 1024)
    private var playbackStarted = false
    private var prebufferBytes = 0
    private var startThresholdBytes = 0
    private var fadeApplied = false
    /** Diagnostics for the navigation PCM energy gate; it is not involved in audio output. */
    private var navPcmGateReportedAudible: Boolean? = null
    private var navPcmLowRunMs = 0L
    private var navPcmAudibleChunks = 0L
    private var navPcmIgnoredSilentChunks = 0L
    /** Gain written into the previous music buffer, so a change ramps instead of stepping. */
    private var lastMediaGain = 1f
    private var droppedPacketsLogged = false
    private var firstAacPayloadLogged = false
    private var firstOpusShortPacketLogged = false
    private var firstInputQueuedLogged = false
    private var inputQueued = 0
    private var inputDropped = 0
    private var shortOpusPackets = 0
    private var decoderUnavailablePackets = 0
    private var outputBuffers = 0
    private var firstPcmLogged = false
    private val packetsReceived = AtomicInteger()
    private val packetsDropped = AtomicInteger()
    private val lastArrivalNs = AtomicLong()
    private val maxArrivalGapMs = AtomicLong()
    private val frameBytes = if (format.channels >= 2) 4 else 2
    private var totalWrittenFrames = 0L
    private var writtenFramesThisWindow = 0L
    private var writeErrorsThisWindow = 0
    private var lastWriteErrorCode: Int? = null
    private var zeroWritesThisWindow = 0
    private var partialWritesThisWindow = 0
    private var lastPlaybackHeadFrames: Long? = null
    private var maxWriteMs = 0L
    private var statsWindowStartNs = 0L
    private var statsLastUnderruns = 0
    private var bytesPerSecond = 0
    private val bufferProgress = AudioBufferProgress(if (format.channels >= 2) 4 else 2)
    private var underrunsAtPlaybackStart = 0
    private var headAtPlaybackStart = 0
    private var lastUnderrunSeen = 0
    private var clockTrim: MediaClockTrim? = null
    private var lastPcmWriteNs = 0L
    private var rebufferCount = 0
    private var blockedWritesThisWindow = 0
    private var longestBlockedWriteMs = 0L
    private var unsentPcmBytesThisWindow = 0L
    private var unsentPcmBytesTotal = 0L
    private var diagnosticStage = "starting"
    private var lastDecoderOutputMetadata: String? = null
    private var decoderOutputReports = 0
    private val thread = Thread(::run, "carplay-audio").apply { isDaemon = true }

    fun start() {
        if (started) return
        started = true
        thread.start()
    }

    fun submit(rtp: ByteArray, sample: Int) {
        if (!started) {
            submitPacket(rtp, sample)
            return
        }
        packetsReceived.incrementAndGet()
        val now = System.nanoTime()
        val previous = lastArrivalNs.getAndSet(now)
        if (previous != 0L) maxArrivalGapMs.accumulateAndGet((now - previous) / 1_000_000L, ::maxOf)
        newestRtpSample = sample

        // AirPlay's advertised RTP redundancy places recent frames in front of the current one.
        // Feed them oldest-first; submitPacket drops samples that are already behind the queue.
        val redundant = if (rtp.size > 12) {
            AudioRedundancy.unpack(rtp.copyOfRange(12, rtp.size), format.payloadType)
        } else {
            null
        }
        if (redundant != null) {
            if (redundancyReports < 3) {
                redundancyReports++
                report(
                    "Audio: RTP redundancy unpacked audioType=${format.audioType} " +
                        "frames=${redundant.size} bytes=${rtp.size}",
                )
            }
            val header = rtp.copyOfRange(0, 12)
            redundant.sortedByDescending { it.sampleOffset }.forEach { frame ->
                val frameSample = sample - frame.sampleOffset
                submitPacket(header + frame.payload, frameSample)
            }
        } else {
            submitPacket(rtp, sample)
        }
    }

    private fun submitPacket(rtp: ByteArray, sample: Int) {
        if (started) {
            if (!acceptSample(sample)) return
            // Hold short Wi-Fi bursts intact. If compressed audio remains well behind the
            // configured buffer, skip only stale undecoded packets to catch up to the live song.
            val removed = mediaLagGuard?.recover(queue, newestRtpSample, AudioPacket::sample, System.nanoTime()) ?: 0
            if (removed > 0) {
                packetsDropped.addAndGet(removed)
                if (lagRecoveryReports < MAX_REBUFFER_REPORTS) {
                    lagRecoveryReports++
                    report("Audio: stale media packet backlog recovered audioType=${format.audioType} " +
                        "packetsDiscarded=$removed remaining=${queue.size}")
                }
            }
        }
        if (!started || !queue.offer(AudioPacket(rtp, sample))) {
            if (started) packetsDropped.incrementAndGet()
            if (started && !droppedPacketsLogged) {
                droppedPacketsLogged = true
                Log.w(TAG, "audio queue full; dropping newest packets to bound latency")
                report("Audio: queue full audioType=${format.audioType}")
            }
        } else if (started) {
            lastQueuedSample = sample
        }
    }

    /**
     * Redundant frames are old by design. Queue a frame only when it advances the RTP timeline;
     * this avoids replaying audio already heard while still filling a gap that has not been queued.
     */
    private fun acceptSample(sample: Int): Boolean {
        val last = lastQueuedSample ?: return true
        val delta = (sample.toLong() - last.toLong()) and 0xffff_ffffL
        if (delta == 0L) return false
        if (delta <= 0x8000_0000L) return true // newer (or a normal forward wrap)
        val backwards = 0x1_0000_0000L - delta
        // A frame older than the queue is redundant and must not be appended out of order. A
        // much older timestamp is a track/stream reset, not a redundant frame, so accept it.
        return backwards > 16L * format.rtpClockRate
    }

    override fun close() {
        running = false
        thread.interrupt()
        // 0 = this music session is gone; the car's rhythm holder must stop watching it.
        if (format.audioType == "media") {
            onMediaTrackSession?.invoke(0)
            MusicReactiveBus.reset()
        }
    }

    private fun run() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        try {
            runCatching { report("Audio: starting api=${Build.VERSION.SDK_INT} " +
                "audioType=${format.audioType} codec=${format.codec} rate=${format.sampleRate} channels=${format.channels} " +
                "mapping=${if (advancedAudioChannelMapping) "automotive" else "mobile"} " +
                "mediaChannel=$mediaChannel navigationChannel=$navigationChannel focus=$audioFocusEnabled") }
            when (format.codec) {
                AudioCodecKind.AAC_LC -> configureCodec(MediaFormat.MIMETYPE_AUDIO_AAC)
                AudioCodecKind.OPUS -> configureCodec(MediaFormat.MIMETYPE_AUDIO_OPUS)
                AudioCodecKind.LPCM -> Unit
            }
            createTrack()
            diagnosticStage = "focus"
            requestAudioFocus()
            while (running) {
                diagnosticStage = "packet"
                queue.poll(AUDIO_POLL_MILLIS, TimeUnit.MILLISECONDS)?.let(::handle)
                // Output becomes ready asynchronously, including after the last packet of a burst.
                // Waiting for the next UDP packet can strand decoded sound for hundreds of ms.
                diagnosticStage = "decoder-output"
                codec?.let(::drainCodec)
                diagnosticStage = "buffer-maintenance"
                maintainPlaybackBuffer()
                diagnosticStage = "stats"
                logStatsIfDue()
                monitorAudible()
            }
        } catch (_: InterruptedException) {
            // Worker shut down.
        } catch (error: Exception) {
            if (running) {
                Log.e(TAG, "audio renderer worker failed", error)
                reportFailure(error)
            }
        } catch (error: LinkageError) {
            // Record an unsupported platform API without changing the existing crash semantics.
            if (running) reportFailure(error)
            throw error
        } finally {
            runCatching { logStatsIfDue(force = true) }
            release()
        }
    }

    private fun configureCodec(mime: String) {
        diagnosticStage = "decoder-format"
        val mediaFormat = MediaFormat().apply {
            setString(MediaFormat.KEY_MIME, mime)
            setInteger(MediaFormat.KEY_SAMPLE_RATE, format.sampleRate)
            setInteger(MediaFormat.KEY_CHANNEL_COUNT, format.channels)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                setInteger(MediaFormat.KEY_IS_ADTS, 1)
                setByteBuffer("csd-0", ByteBuffer.wrap(aacAudioSpecificConfig()))
            } else {
                setByteBuffer("csd-0", ByteBuffer.wrap(opusHead()))
                setByteBuffer("csd-1", ByteBuffer.wrap(opusCodecDelay()))
                setByteBuffer("csd-2", ByteBuffer.wrap(opusSeekPreRoll()))
            }
        }
        if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
            Log.i(
                TAG,
                "audio AAC config rate=${format.sampleRate} channels=${format.channels} " +
                    "csd0=${aacAudioSpecificConfig().toHexString()}",
            )
        }
        codec = try {
            MediaCodecStartup.create(
                create = { diagnosticStage = "decoder-create"; MediaCodec.createDecoderByType(mime) },
                configure = { diagnosticStage = "decoder-configure"; it.configure(mediaFormat, null, null, 0) },
                start = { diagnosticStage = "decoder-start"; it.start() },
                release = { it.release() },
            ).also {
                // A vendor name getter or diagnostic callback must not discard a started codec.
                runCatching {
                    val name = it.name
                    Log.i(TAG, "audio decoder configured mime=$mime name=$name")
                    report("Audio: decoder ready audioType=${format.audioType} codec=${format.codec} name=$name")
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "audio decoder configuration failed mime=$mime", error)
            reportFailure(error)
            null
        }
    }

    private fun createTrack() {
        diagnosticStage = "track-buffer-size"
        val encoding = AndroidAudioFormat.ENCODING_PCM_16BIT
        val channelMask = if (format.channels >= 2) AndroidAudioFormat.CHANNEL_OUT_STEREO
        else AndroidAudioFormat.CHANNEL_OUT_MONO
        val minBuffer = AudioTrack.getMinBufferSize(format.sampleRate, channelMask, encoding)
        if (minBuffer <= 0) {
            Log.e(TAG, "AudioTrack buffer size unavailable rate=${format.sampleRate} channels=${format.channels}")
            runCatching { report("Audio: track unavailable api=${Build.VERSION.SDK_INT} stage=$diagnosticStage " +
                "audioType=${format.audioType} codec=${format.codec} rate=${format.sampleRate} " +
                "channels=${format.channels} minBufferResult=$minBuffer") }
            return
        }
        val selection = mappedSelection()
        mappedChannel = selection.channel
        val streamOverride = channelOverride(selection.channel)
        var attributes = audioAttributesFor(selection, streamOverride)
        trackAttributes = attributes
        val plan = MediaAudioBuffer.plan(
            selection.channel == AudioChannel.MEDIA,
            format.sampleRate, format.channels, minBuffer, mediaBufferMillis,
            prompt = selection.channel == AudioChannel.NAVIGATION ||
                selection.channel == AudioChannel.ASSISTANT,
            // Prompts are short; a large track both delays the first word and makes the
        // non-blocking writer drop tails. Cap it at the prompt buffer (start level 200 ms).
        promptBufferMillis = minOf(navigationBufferMillis, MediaAudioBuffer.PROMPT_MILLIS),
            callMillis = callBufferMillis,
        )
        bytesPerSecond = format.sampleRate * frameBytes
        val built: AudioTrack
        var routeLabel: String
        diagnosticStage = "track-build"
        if (streamOverride == 0) {
            attributes = audioAttributesFor(selection)
            routeLabel = "usage"
            built = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(pcmFormat(encoding, channelMask))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(plan.trackBufferBytes)
                .build()
        } else {
            val streamType = streamOverride
            routeLabel = "streamType=$streamType"
            built = LegacyAudioFallback.build(
                createLegacy = {
                    AudioTrack(streamType, format.sampleRate, channelMask, encoding,
                        plan.trackBufferBytes, AudioTrack.MODE_STREAM)
                },
                isInitialized = { it.state == AudioTrack.STATE_INITIALIZED },
                release = { it.release() },
                createFallback = {
                    diagnosticStage = "track-fallback-build"
                    routeLabel = "streamType=$streamType(fallback=usage)"
                    Log.w(TAG, "streamType=$streamType rejected by this ROM; falling back to usage-based track")
                    attributes = audioAttributesFor(selection)
                    AudioTrack.Builder()
                        .setAudioAttributes(attributes)
                        .setAudioFormat(pcmFormat(encoding, channelMask))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setBufferSizeInBytes(plan.trackBufferBytes)
                        .build()
                },
            )
        }
        track = built
        lastUnderrunSeen = built.underrunCount
        // Only the music channel: the car's rhythm follows one music session, and handing it a
        // prompt or call track would make the lamps chase the wrong thing.
        if (format.audioType == "media") {
            val sessionId = runCatching { built.audioSessionId }.getOrDefault(0)
            report("Ambient: media track session=$sessionId")
            onMediaTrackSession?.invoke(sessionId)
        }
        diagnosticStage = "track-attributes"
        trackAttributes = audioTrackAttributesForFocus(built, attributes)
        diagnosticStage = "track-capacity"
        val capacityBytes = built.bufferSizeInFrames * frameBytes
        startThresholdBytes = MediaAudioBuffer.startBytesFor(plan.startBytes, capacityBytes, PREBUFFER_WRITE_CHUNK_BYTES)
        val capacityFrames = (capacityBytes / frameBytes).toLong()
        // The app-side write queue cannot reach the nominal one-second start threshold on every
        // platform: part of the AudioTrack buffer lives in the server and the writer blocks with
        // roughly half the reported capacity still queued. Using the start threshold as the
        // controller target then drove the trim to -1.5% and kept it there (field 2026-11-16),
        // which is audible pitch loss even without a single underrun. Target the real midpoint.
        // Keep the long-term clock correction, but apply it through AudioTrack PlaybackParams so
        // speed changes use the platform's pitch-preserving time-stretch. Never fall back to the
        // pitch-changing setPlaybackRate path on a device that supports PlaybackParams; if the
        // platform rejects it, disable the trim and stay at 48 kHz.
        clockTrim = if (!bufferedAudio && mappedChannel == AudioChannel.MEDIA && ENABLE_CLOCK_TRIM) {
            MediaClockTrim(
                sampleRate = format.sampleRate,
                targetFrames = (startThresholdBytes / frameBytes).toLong(),
                measuresTarget = true,
            )
        } else {
            null
        }
        val trackMetadata = runCatching {
            "api=${Build.VERSION.SDK_INT} trackState=${built.state} trackRate=${built.sampleRate} " +
                "usage=${trackAttributes?.usage} contentType=${trackAttributes?.contentType} " +
                "attributesSource=${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "track" else "configured"}"
        }.getOrDefault("api=${Build.VERSION.SDK_INT} trackMetadata=unavailable")
        report("Audio: ready audioType=${format.audioType} codec=${format.codec} " +
            "rate=${format.sampleRate} channels=${format.channels} " +
            "route=$routeLabel " +
            "bufferMs=${capacityBytes * 1000L / bytesPerSecond} startMs=${startThresholdBytes * 1000L / bytesPerSecond} " +
            trackMetadata)
        Log.i(
            TAG,
            "audio track prepared type=${format.payloadType} audioType=${format.audioType} " +
                "codec=${format.codec} " +
                "rate=${format.sampleRate} channels=${format.channels} " +
                "route=$routeLabel " +
                "buffer=${capacityBytes * 1000L / bytesPerSecond}ms start=${startThresholdBytes * 1000L / bytesPerSecond}",
        )
        Log.i(
            TAG,
            "audio route type=${format.payloadType} audioType=${format.audioType} " +
                "mode=${if (advancedAudioChannelMapping) AudioChannelMappingMode.AUTOMOTIVE_BUS else AudioChannelMappingMode.MOBILE_COMPATIBLE} " +
                "channel=${selection.channel} usage=${usageFor(selection.channel)} " +
                "contentType=${contentTypeFor(selection.contentType)} " +
                "streamOverride=$streamOverride " +
                "focus=${if (audioFocusEnabled) "on" else "off"}",
        )
    }

    /** 0 uses usage-based routing; 1–20 attempt legacy stream types supported by the head unit. */
    private fun channelOverride(channel: AudioChannel): Int = when (channel) {
        AudioChannel.MEDIA -> mediaChannel
        AudioChannel.NAVIGATION -> navigationChannel
        else -> 0
    }

    private fun audioAttributesFor(
        selection: AudioChannelSelection,
        streamOverride: Int,
    ): AudioAttributes {
        if (streamOverride in AudioManager.STREAM_SYSTEM..AudioManager.STREAM_ACCESSIBILITY) {
            // Android accepts only its defined legacy stream IDs here. BYD audio policy can
            // map these standard streams to vehicle outputs; arbitrary channel numbers are
            // not valid AudioAttributes legacy stream types.
            try {
                return AudioAttributes.Builder().setLegacyStreamType(streamOverride).build()
            } catch (error: Exception) {
                Log.w(TAG, "legacy audio stream $streamOverride rejected; keeping usage routing", error)
            }
        }
        return AudioAttributes.Builder()
            .setUsage(usageFor(selection.channel))
            .setContentType(contentTypeFor(selection.contentType))
            .build()
    }

    private fun mappedSelection(): AudioChannelSelection {
        val mode = if (advancedAudioChannelMapping) {
            AudioChannelMappingMode.AUTOMOTIVE_BUS
        } else {
            AudioChannelMappingMode.MOBILE_COMPATIBLE
        }
        return AudioChannelMapper.map(
            audioType = format.audioType,
            payloadType = format.payloadType,
            mode = mode,
        )
    }

    private fun audioAttributesFor(selection: AudioChannelSelection): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(usageFor(selection.channel))
            .setContentType(contentTypeFor(selection.contentType))
            .build()

    /**
     * Notices when our music stops coming out of the speakers without the track being closed.
     *
     * A call, Siri or a voice message takes the audio route while the AudioTrack stays open, so
     * nothing else here fires; the car's spectrum then sits on a session that no longer produces
     * sound and the lamps freeze. The playback head is the only local proof that we are audible:
     * a head that has not moved for two seconds marks a stall, and its first movement afterwards
     * is the moment the route came back.
     */
    private fun monitorAudible() {
        if (mappedChannel != AudioChannel.MEDIA) return
        val playing = track ?: return
        val head = runCatching { playing.playbackHeadPosition }.getOrDefault(-1)
        if (head < 0) return
        val now = SystemClock.elapsedRealtime()
        if (head != lastHeadPosition) {
            lastHeadPosition = head
            lastHeadMovedAt = now
            if (mediaStalled) {
                mediaStalled = false
                report("Audio: media audible again")
                onMediaHeard?.invoke()
            }
            return
        }
        if (!mediaStalled && now - lastHeadMovedAt > audibleStallMillis) {
            mediaStalled = true
            report("Audio: media silent while the track stays open")
        }
    }

    /**
     * Shares a sink-level focus request across all active non-navigation renderers.
     * Navigation guidance intentionally takes no focus: it overlays media without ducking it.
     */
    private fun requestAudioFocus() {
        val channel = mappedChannel ?: return
        val attributes = trackAttributes ?: return
        if (channel == AudioChannel.NAVIGATION) {
            Log.i(TAG, "audio focus skipped channel=NAVIGATION; overlays without ducking")
            return
        }
        track?.let { audioFocusCoordinator.acquire(it, channel, attributes) }
    }

    private fun abandonAudioFocus() {
        track?.let(audioFocusCoordinator::release)
    }

    /** Forwarded from AndroidMediaSink when the phone sends its duckAudio/unduckAudio commands. */
    fun duckAudioFor(durationMs: Long) = audioFocusCoordinator.duckFor(durationMs)
    fun unduckAudio() = audioFocusCoordinator.unduck()

    private fun pcmFormat(encoding: Int, channelMask: Int) = AndroidAudioFormat.Builder()
        .setSampleRate(format.sampleRate)
        .setChannelMask(channelMask)
        .setEncoding(encoding)
        .build()

    private fun streamType(): Int {
        val mode = if (advancedAudioChannelMapping) {
            AudioChannelMappingMode.AUTOMOTIVE_BUS
        } else {
            AudioChannelMappingMode.MOBILE_COMPATIBLE
        }
        return AudioChannelMapper.map(
            audioType = format.audioType,
            payloadType = format.payloadType,
            mode = mode,
            navigationStreamType = navigationStreamType,
        ).streamType
    }

    private fun aacAudioSpecificConfig(): ByteArray {
        val frequencyIndex = MediaCodecSupport.aacFrequencyIndex(format.sampleRate)
        val value = (AAC_OBJECT_TYPE_LC shl 11) or
            (frequencyIndex shl 7) or
            (format.channels.coerceIn(1, 7) shl 3)
        return byteArrayOf((value ushr 8).toByte(), value.toByte())
    }

    private fun usageFor(channel: AudioChannel): Int = when (channel) {
        AudioChannel.MEDIA -> AudioAttributes.USAGE_MEDIA
        AudioChannel.PHONE -> AudioAttributes.USAGE_VOICE_COMMUNICATION
        AudioChannel.ASSISTANT -> AudioAttributes.USAGE_ASSISTANT
        AudioChannel.NAVIGATION -> AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
    }

    private fun contentTypeFor(contentType: AudioContentType): Int = when (contentType) {
        AudioContentType.MUSIC -> AudioAttributes.CONTENT_TYPE_MUSIC
        AudioContentType.SPEECH -> AudioAttributes.CONTENT_TYPE_SPEECH
    }

    /** Minimal OpusHead CSD for the mono 48 kHz stream CarPlay negotiates. */
    private fun opusHead(): ByteArray {
        val head = ByteArray(19)
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(head, 0)
        head[8] = 1
        head[9] = format.channels.toByte()
        head[10] = 0x38
        head[11] = 0x01
        head[12] = format.sampleRate.toByte()
        head[13] = (format.sampleRate ushr 8).toByte()
        head[14] = (format.sampleRate ushr 16).toByte()
        head[15] = (format.sampleRate ushr 24).toByte()
        return head
    }

    private fun opusCodecDelay(): ByteArray =
        java.nio.ByteBuffer.allocate(8)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putLong(OPUS_CODEC_DELAY_NANOS)
            .array()

    private fun opusSeekPreRoll(): ByteArray =
        java.nio.ByteBuffer.allocate(8)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putLong(OPUS_SEEK_PRE_ROLL_NANOS)
            .array()

    private fun handle(packet: AudioPacket) {
        val rtp = packet.rtp
        val timestampUs = sampleTimestampUs(packet.sample)
        when (format.codec) {
            AudioCodecKind.LPCM -> writePcm(byteSwapS16(rtp.copyOfRange(12, rtp.size)))
            AudioCodecKind.AAC_LC -> {
                val accessUnit = rtp.copyOfRange(12, rtp.size)
                if (accessUnit.isNotEmpty()) {
                    if (!firstAacPayloadLogged) {
                        firstAacPayloadLogged = true
                        Log.i(
                            TAG,
                            "audio AAC access unit bytes=${accessUnit.size}",
                        )
                    }
                    feedCodec(
                        MediaCodecSupport.adtsFrame(accessUnit, format.sampleRate, format.channels),
                        timestampUs,
                    )
                }
            }
            AudioCodecKind.OPUS -> {
                val accessUnit = rtp.copyOfRange(12, rtp.size)
                if (accessUnit.size < MIN_OPUS_PACKET_BYTES) {
                    shortOpusPackets++
                    if (!firstOpusShortPacketLogged) {
                        firstOpusShortPacketLogged = true
                        Log.i(
                            TAG,
                            "audio Opus skipping short packet bytes=${accessUnit.size}",
                        )
                    }
                    return
                }
                feedCodec(accessUnit, timestampUs)
            }
        }
    }

    private fun sampleTimestampUs(sample: Int): Long =
        (sample.toLong() and 0xffff_ffffL) * 1_000_000L / format.sampleRate

    private fun feedCodec(payload: ByteArray, presentationTimeUs: Long) {
        val codec = codec ?: run { decoderUnavailablePackets++; return }
        diagnosticStage = "decoder-input"
        var index = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (index < 0) {
            // A blocking track write can leave decoded output queued long enough that every
            // input buffer is still owned by the codec. Drain that output once and retry before
            // discarding a whole AAC frame; the old first-failure drop produced up to 40 missing
            // audio frames in one music stream (the audible clicks/gaps in the field log).
            drainCodec(codec)
            index = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        }
        if (index < 0) {
            inputDropped++
            if (inputDropped == 1) {
                Log.w(
                    TAG,
                    "audio decoder input unavailable codec=${format.codec} " +
                        "queued=$inputQueued dropped=$inputDropped",
                )
            }
            return
        }
        val input = codec.getInputBuffer(index) ?: return
        input.clear()
        if (payload.size <= input.remaining()) {
            input.put(payload)
            codec.queueInputBuffer(index, 0, payload.size, presentationTimeUs, 0)
            inputQueued++
            if (!firstInputQueuedLogged) {
                firstInputQueuedLogged = true
                Log.i(
                    TAG,
                    "audio decoder first input codec=${format.codec} bytes=${payload.size}",
                )
            }
        } else {
            codec.queueInputBuffer(index, 0, 0, 0, 0)
            inputDropped++
        }
        drainCodec(codec)
    }

    /**
     * Moves every decoded PCM buffer the codec has ready into the track.
     *
     * Called from the loop and inline from [feedCodec], so it must always make progress and never
     * hold an output buffer: a hold here starves the decoder's input side and freezes audio (a
     * back-pressure experiment did exactly that: `outputBuffers` stayed at 0 while `inputDropped`
     * climbed).
     */
    private fun drainCodec(codec: MediaCodec) {
        diagnosticStage = "decoder-output"
        val info = MediaCodec.BufferInfo()
        while (running) {
            diagnosticStage = "decoder-output"
            val index = codec.dequeueOutputBuffer(info, 0)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    // Vendor metadata inspection must not interrupt otherwise working playback.
                    if (decoderOutputReports < 4) runCatching {
                        val outputFormat = codec.outputFormat
                        val metadata = "rate=${outputFormat.intOrNull(MediaFormat.KEY_SAMPLE_RATE)} " +
                            "channels=${outputFormat.intOrNull(MediaFormat.KEY_CHANNEL_COUNT)} " +
                            "pcmEncoding=${outputFormat.intOrNull(MediaFormat.KEY_PCM_ENCODING)}"
                        if (metadata != lastDecoderOutputMetadata) {
                            lastDecoderOutputMetadata = metadata
                            decoderOutputReports++
                            report("Audio: decoded format audioType=${format.audioType} codec=${format.codec} $metadata")
                        }
                    }
                }
                index >= 0 -> {
                    val size = info.size
                    if (size > 0) {
                        outputBuffers++
                        if (outputBuffers == 1 || outputBuffers % DECODED_BUFFER_LOG_INTERVAL == 0) {
                            Log.i(
                                TAG,
                                "audio decoder output codec=${format.codec} " +
                                    "buffers=$outputBuffers bytes=$size " +
                                    "queued=$inputQueued dropped=$inputDropped",
                            )
                        }
                    }
                    if (size > 0) {
                        val output = codec.getOutputBuffer(index)
                        if (output != null) {
                            if (size > pcm.size) pcm = ByteArray(size)
                            output.position(info.offset)
                            output.limit(info.offset + size)
                            output.get(pcm, 0, size)
                            writePcm(pcm, 0, size)
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                else -> return
            }
        }
    }

    /**
     * One place for "these bytes will never reach the player": counts them for the report.
     *
     * They are deliberately *not* subtracted from [AudioBufferProgress]: the ledger counts bytes
     * that were actually written, and a dropped frame was never added to it. Subtracting it again
     * made the trim believe a completely full track was only 4 % over target, so it held its old
     * -1.5 % rate while the write path kept dropping ~1.5 % of the music (the field crackle,
     * 2026-10-23).
     */
    private fun recordLostPcm(bytes: Long) {
        if (bytes <= 0) return
        unsentPcmBytesThisWindow += bytes
        unsentPcmBytesTotal += bytes
    }

    /**
     * Writes one decoded frame without blocking the decode loop.
     *
     * `WRITE_BLOCKING` parked the `carplay-audio` thread for 320-360 ms whenever the track was
     * full (field measurement on a 2026 OPPO, Android 15). While it was parked, decoded packets
     * piled up behind it and the track drained to its rebuffer floor. A non-blocking write keeps
     * the loop turning, and a short bounded retry still lets a frame land as soon as the track has
     * room instead of dropping it: an A/B on the same phone showed every dropped frame costing a
     * rebuffer, so dropping eagerly is the worse trade. A frame that finds no room within
     * [BLOCKING_WRITE_DEADLINE_NS] is dropped and counted in `unsentPcmBytes`.
     */
    /**
     * Scales music PCM by the current duck level.
     *
     * Tracks are created with ENCODING_PCM_16BIT, so the samples are signed 16-bit little
     * endian. This is the one attenuation a head unit cannot override: some ROMs pin an app
     * track's volume at 100 %, which is exactly why a duck applied through setStereoVolume()
     * alone could be inaudible (field 2026-10-25).
     */
    private fun applyMediaGain(data: ByteArray, offset: Int, length: Int) {
        val gain = audioFocusCoordinator.currentMediaGain()
        val from = lastMediaGain
        // A level change is applied as a ramp across one buffer instead of a step at its edge, so
        // moving the setting while music plays never clicks (field 2026-10-29: the old build moved
        // the track volume twice in 50 ms and the music stuttered).
        // Only skip the PCM work when the level really is unity. A boost (>1) must be applied to
        // every buffer, not only to the one that ramped up to it.
        if (gain >= 0.999f && gain <= 1.001f && from >= 0.999f && from <= 1.001f) return
        val end = offset + (length / 2) * 2
        val samples = (end - offset) / 2
        if (samples <= 0) return
        lastMediaGain = gain
        val step = (gain - from) / samples
        var applied = from
        var i = offset
        while (i < end) {
            val sample = (data[i + 1].toInt() shl 8) or (data[i].toInt() and 0xFF)
            val scaled = (sample * applied).toInt().coerceIn(-32768, 32767)
            data[i] = scaled.toByte()
            data[i + 1] = (scaled shr 8).toByte()
            applied += step
            i += 2
        }
    }

    private fun writePcm(data: ByteArray, offset: Int = 0, length: Int = data.size) {
        val track = track ?: return
        diagnosticStage = "track-write"
        if (!firstPcmLogged && length > 0) {
            firstPcmLogged = true
            Log.i(
                TAG,
                "audio first PCM type=${format.payloadType} bytes=$length",
            )
        }
        if (!fadeApplied) {
            applyFadeIn(data, offset, length)
            fadeApplied = true
        }
        // Music is scaled here as well as through the track volume: a head unit that pins our
        // track at 100 % would otherwise make the navigation duck inaudible.
        if (mappedChannel == AudioChannel.MEDIA) {
            applyMediaGain(data, offset, length)
            // 只在真正出声后取样：预缓冲的约 1 秒如果也算进去，射线会比音乐早亮。
            if (playbackStarted) {
                // 取景窗“射线”主题只在本地读这个包络；抽样几百个点，不做 FFT，也不分配内存。
                MusicReactiveBus.analyzePcm(data, offset, length, format.channels)
            }
        }
        // A guidance prompt is short and carries meaning, so losing frames from it is audible as a
        // clipped word. It therefore waits much longer than music before giving up on a frame, and
        // since it has its own track and thread this never delays the music path. Without this the
        // 20 ms music window would clip navigation prompts that the old blocking write used to
        // deliver in full.
        // Upstream writes every PCM stream blocking. The bounded non-blocking prompt
        // path dropped frames as soon as the large prompt track filled; prompt audio
        // then arrived with gaps and audible artefacts.
        val deadlineNs = BLOCKING_WRITE_DEADLINE_NS
        val deadline = System.nanoTime() + deadlineNs
        var written = 0
        while (written < length && running) {
            val writeLength = if (playbackStarted) {
                length - written
            } else {
                minOf(length - written, PREBUFFER_WRITE_CHUNK_BYTES)
            }
            val writeStarted = System.nanoTime()
            diagnosticStage = "track-write"
            // Media writes block on every Android version. The 10-17 build that sounds clean
            // (phone and car) used this path; the non-blocking variant drops ~1.5 % of the PCM
            // whenever the track is full, and on this route that is audible as crackle. The
            // bounded non-blocking path stays for navigation prompts, which have their own track.
            val writeMode = AudioTrack.WRITE_BLOCKING
            val count = track.write(data, offset + written, writeLength, writeMode)
            val writeMs = (System.nanoTime() - writeStarted) / 1_000_000L
            maxWriteMs = maxOf(maxWriteMs, writeMs)
            if (writeMs >= BLOCKED_WRITE_MS) {
                blockedWritesThisWindow++
                if (writeMs > longestBlockedWriteMs) longestBlockedWriteMs = writeMs
                // A blocked write alone is not proof that audio was lost; the track can be full
                // for normal burstiness and the old code then reset the trim every five seconds,
                // producing repeated pitch jumps. Only an actually dropped frame (below) is a
                // hard overflow signal; ordinary full-track pressure stays with the level loop.
            }
            if (count < 0) {
                writeErrorsThisWindow++
                lastWriteErrorCode = count
                break
            }
            if (count == 0) {
                // Full track: nothing was consumed. Retry briefly while the frame is still worth
                // playing, so the decode loop never sleeps for hundreds of ms inside one write.
                zeroWritesThisWindow++
                if (System.nanoTime() >= deadline) {
                    recordLostPcm((length - written).toLong())
                    // A dropped frame is direct proof that the track is full: tell the clock trim
                    // immediately instead of waiting for its averaged level to cross a threshold.
                                        break
                }
                // Park instead of yield: yielding here spun up to 715k times per 5 s window on a
                // full track (measured 2026-10-21), and that CPU burn starved the network receive
                // threads - it showed up as 1.2-1.4 s "Wi-Fi gaps" in the same windows. One
                // millisecond still gives ~20 attempts inside the deadline for the track to drain.
                LockSupport.parkNanos(MICRO_WAIT_NS)
                continue
            }
            if (count < writeLength) partialWritesThisWindow++
            val writtenOffset = offset + written
            written += count
            val framesWritten = count / frameBytes
            totalWrittenFrames += framesWritten
            writtenFramesThisWindow += framesWritten
            bufferProgress.written(count)
            lastPcmWriteNs = System.nanoTime()
            if (mappedChannel == AudioChannel.NAVIGATION) {
                // A successful write can be digital silence or a low-level keepalive. Only PCM
                // with real signal energy may extend the guidance tail that routes the wheel
                // keys, requests navigation focus and holds speed-volume media writes.
                val rms = NavigationPcmGate.measureRms(data, writtenOffset, count)
                val audible = NavigationPcmGate.isAudible(rms)
                val chunkMs = if (format.sampleRate > 0) {
                    (count / frameBytes).toLong() * 1_000L / format.sampleRate
                } else 0L
                if (audible) {
                    navPcmAudibleChunks++
                    navPcmLowRunMs = 0L
                    runCatching { onNavigationFrame() }
                    if (navPcmGateReportedAudible != true) {
                        navPcmGateReportedAudible = true
                        report(
                            "Audio: navigation PCM type=${format.audioType} payload=${format.payloadType} " +
                                "rmsDb=${String.format(java.util.Locale.US, "%.1f", NavigationPcmGate.dbfs(rms))} " +
                                "thresholdDb=${NavigationPcmGate.MIN_RMS_DBFS} accepted=true " +
                                "audibleChunks=$navPcmAudibleChunks ignoredSilentChunks=$navPcmIgnoredSilentChunks",
                        )
                    }
                } else {
                    navPcmIgnoredSilentChunks++
                    navPcmLowRunMs += chunkMs
                    if (navPcmGateReportedAudible == null || (navPcmGateReportedAudible == true && navPcmLowRunMs >= 250L)) {
                        navPcmGateReportedAudible = false
                        report(
                            "Audio: navigation PCM type=${format.audioType} payload=${format.payloadType} " +
                                "rmsDb=${String.format(java.util.Locale.US, "%.1f", NavigationPcmGate.dbfs(rms))} " +
                                "thresholdDb=${NavigationPcmGate.MIN_RMS_DBFS} accepted=false " +
                                "lowRunMs=$navPcmLowRunMs audibleChunks=$navPcmAudibleChunks " +
                                "ignoredSilentChunks=$navPcmIgnoredSilentChunks reason=below-energy-threshold",
                        )
                    }
                }
            }
            if (!playbackStarted) {
                prebufferBytes += count
                if (prebufferBytes >= startThresholdBytes) {
                    startPlayback(track)
                    Log.i(TAG, "audio playback started type=${format.payloadType}")
                }
            }
            if (playbackStarted) trimClock(track)
        }
        if (written > 0) {
            val pending = if (playbackStarted) {
                totalWrittenFrames - (track.playbackHeadPosition.toLong() and 0xffff_ffffL)
            } else {
                null
            }
            // The call's echo reference is appended after the write, with the audio still queued
            // ahead of the speaker. That anchors the speaker clock; the microphone then asks for
            // exactly the samples that were playing while it captured its frame.
            echoReference()?.append(
                data,
                offset,
                written,
                format.channels.coerceIn(1, 2),
                pending,
                System.nanoTime(),
            )
        }
    }

    /**
     * Keeps the head unit's music clock in step with the iPhone's (#610): a head unit that plays
     * fast drains the start buffer and pauses for a rebuffer every minute or two. Only the music
     * channel is trimmed - a call's echo reference must stay exact.
     */
    private fun trimClock(track: AudioTrack) {
        val trim = clockTrim ?: return
        val now = System.nanoTime()
        val compressedRtpFrames = mediaLagGuard?.pendingFrames(queue, newestRtpSample, AudioPacket::sample)
            ?: 0L
        val compressedPcmFrames = compressedRtpFrames * format.sampleRate /
            format.rtpClockRate.coerceAtLeast(1)
        val head = track.playbackHeadPosition
        val queuedFrames = bufferProgress.queuedBytes(head) / frameBytes
        trim.sample(
            queuedFrames,
            now,
            compressedPcmFrames,
            headMoving = head != headAtPlaybackStart,
        )
        val rate = trim.rateDue(now) ?: return
        val applied = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                track.playbackParams = PlaybackParams().setSpeed(rate.toFloat() / format.sampleRate)
                    .setPitch(1f)
            } else {
                @Suppress("DEPRECATION")
                track.playbackRate = rate
            }
            track.playbackHeadPosition
        }
        if (applied.isFailure) {
            clockTrim = null
            report(
                "Audio: clock trim off audioType=${format.audioType} rate=$rate " +
                    "cause=${applied.exceptionOrNull()?.javaClass?.simpleName}",
            )
        }
    }

    private fun startPlayback(track: AudioTrack) {
        diagnosticStage = "track-play"
        underrunsAtPlaybackStart = track.underrunCount
        headAtPlaybackStart = track.playbackHeadPosition
        clockTrim?.measureAgain()
        track.play()
        playbackStarted = true
    }

    private fun maintainPlaybackBuffer() {
        val track = track ?: return
        // An actual AudioTrack underrun means the playable buffer was empty. Tell the trim before
        // the next refill: continuing at the +1.5% ceiling is what made the recovery momentary and
        // the next underrun inevitable.
        val underruns = track.underrunCount
        if (underruns > lastUnderrunSeen) {
            lastUnderrunSeen = underruns
                    }
        // Lost frames are already out of the queued estimate (see recordLostPcm), so there is
        // nothing to correct here before asking whether a rebuffer is due.
        if (bufferProgress.shouldRebuffer(mappedChannel == AudioChannel.MEDIA, playbackStarted,
                track.underrunCount > underrunsAtPlaybackStart, queue.isEmpty(), track.playbackHeadPosition,
                // Field data: bursts reached 450-740 ms while the old floor was half the 500 ms
                // start threshold, so one burst drained straight through it. Recover to a full
                // start threshold instead of twice as often.
                startThresholdBytes.toLong())) {
            // The hardware buffer has starved below the recovery floor. Pause without flushing
            // or discarding PCM, then use the configured start threshold again when music resumes.
            track.pause()
            playbackStarted = false
            // Pausing retains queued PCM. Count it toward the restart threshold so a
            // blocking write cannot fill the paused track before we call play().
            prebufferBytes = bufferProgress.queuedBytes(track.playbackHeadPosition)
                .coerceAtMost(startThresholdBytes.toLong()).toInt()
            lastPcmWriteNs = System.nanoTime()
            rebufferCount++
        }
        // A short final burst may never reach the start threshold. Play it after a bounded wait.
        if (!playbackStarted && prebufferBytes > 0 && queue.isEmpty() &&
            System.nanoTime() - lastPcmWriteNs >= BUFFER_TAIL_WAIT_NS) {
            startPlayback(track)
        }
    }

    // Persist counters even during packet starvation, and flush before disconnect releases the track.
    private fun logStatsIfDue(force: Boolean = false) {
        val now = System.nanoTime()
        if (statsWindowStartNs == 0L) statsWindowStartNs = now
        if (!force && now - statsWindowStartNs < STATS_WINDOW_NS) return
        val underruns = track?.underrunCount ?: 0
        val lastRx = lastArrivalNs.get()
        val currentTrack = track
        val playbackHeadFrames = currentTrack?.playbackHeadPosition
            ?.toLong()?.and(0xffff_ffffL)
        val playbackAdvanceFrames = playbackHeadFrames?.let { current ->
            val previous = lastPlaybackHeadFrames
            lastPlaybackHeadFrames = current
            previous?.let { (current - it) and 0xffff_ffffL }
        }
        val queuedFrames = playbackHeadFrames?.let { (totalWrittenFrames - it).coerceAtLeast(0L) }
        val line = "audio stats audioType=${format.audioType} channel=$mappedChannel " +
            "routeType=${currentTrack?.routedDevice?.type ?: -1} codec=${format.codec} " +
            "trackState=${currentTrack?.state ?: -1} playState=${currentTrack?.playState ?: -1} " +
            "sampleRate=${currentTrack?.sampleRate ?: format.sampleRate} " +
            "trackBufferFrames=${currentTrack?.bufferSizeInFrames ?: -1} " +
            "rx=${packetsReceived.getAndSet(0)} " +
            "dropped=${packetsDropped.getAndSet(0)} underruns=+${underruns - statsLastUnderruns} queue=${queue.size} " +
            "playing=$playbackStarted maxGapMs=${maxArrivalGapMs.getAndSet(0)} " +
            "sinceRxMs=${if (lastRx == 0L) -1 else (now - lastRx) / 1_000_000L} maxWriteMs=$maxWriteMs " +
            "blockedWrites=$blockedWritesThisWindow longestBlockedWriteMs=$longestBlockedWriteMs " +
            "unsentPcmBytes=$unsentPcmBytesThisWindow unsentPcmBytesTotal=$unsentPcmBytesTotal " +
            "writtenFrames=$writtenFramesThisWindow totalWrittenFrames=$totalWrittenFrames " +
            "playbackHeadFrames=${playbackHeadFrames ?: -1} playbackAdvanceFrames=${playbackAdvanceFrames ?: -1} " +
            "estimatedQueuedFrames=${queuedFrames ?: -1} writeErrors=$writeErrorsThisWindow " +
            "lastWriteError=${lastWriteErrorCode ?: "none"} zeroWrites=$zeroWritesThisWindow " +
            "partialWrites=$partialWritesThisWindow " +
            "playbackRate=${clockTrim?.rate ?: (currentTrack?.sampleRate ?: format.sampleRate)} " +
            "decoderDroppedTotal=$inputDropped outputBuffersTotal=$outputBuffers rebuffers=$rebufferCount ended=$force"
        Log.i(STATS_TAG, line)
        report(line)
        if (format.codec != AudioCodecKind.LPCM) {
            // Keep this separate: the exported diagnostic recorder caps each line at 700 characters.
            val decoderLine = "Audio: decoder stats audioType=${format.audioType} codec=${format.codec} " +
                "inputQueuedTotal=$inputQueued inputDroppedTotal=$inputDropped " +
                "shortOpusPacketsTotal=$shortOpusPackets decoderUnavailablePacketsTotal=$decoderUnavailablePackets " +
                "outputBuffersTotal=$outputBuffers ended=$force"
            Log.i(STATS_TAG, decoderLine)
            runCatching { report(decoderLine) }
        }
        statsLastUnderruns = underruns
        maxWriteMs = 0L
        blockedWritesThisWindow = 0
        longestBlockedWriteMs = 0L
        unsentPcmBytesThisWindow = 0L
        writtenFramesThisWindow = 0L
        writeErrorsThisWindow = 0
        lastWriteErrorCode = null
        zeroWritesThisWindow = 0
        partialWritesThisWindow = 0
        statsWindowStartNs = now
    }

    private fun reportFailure(error: Throwable) {
        runCatching { report("Audio: renderer failed api=${Build.VERSION.SDK_INT} " +
            "audioType=${format.audioType} codec=${format.codec} stage=$diagnosticStage " +
            MediaFailureSummary.describe(error)) }
    }

    private fun applyFadeIn(data: ByteArray, offset: Int, length: Int) {
        val samples = (length - length % 2) / 2
        val fadeSamples = minOf(samples, maxOf(1, format.sampleRate / 100))
        for (index in 0 until fadeSamples) {
            val position = offset + index * 2
            val sample = (data[position].toInt() and 0xff) or (data[position + 1].toInt() shl 8)
            val scaled = (sample.toLong() * (index + 1) / fadeSamples).toInt()
            data[position] = scaled.toByte()
            data[position + 1] = (scaled shr 8).toByte()
        }
    }

    private fun byteSwapS16(source: ByteArray): ByteArray {
        for (index in 0 until source.size - 1 step 2) {
            val tmp = source[index]
            source[index] = source[index + 1]
            source[index + 1] = tmp
        }
        return source
    }

    @Synchronized
    private fun release() {
        abandonAudioFocus()
        val codec = codec
        this.codec = null
        if (codec != null) {
            try {
                codec.stop()
            } catch (_: Exception) {
                // Best effort.
            }
            try {
                codec.release()
            } catch (_: Exception) {
                // Best effort.
            }
        }
        val track = track
        this.track = null
        if (track != null) {
            try {
                track.pause()
            } catch (_: Exception) {
                // Best effort.
            }
            try {
                track.flush()
            } catch (_: Exception) {
                // Best effort.
            }
            try {
                track.release()
            } catch (_: Exception) {
                // Best effort.
            }
        }
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val AAC_OBJECT_TYPE_LC = 2
        const val MIN_OPUS_PACKET_BYTES = 4
        const val OPUS_CODEC_DELAY_NANOS = 6_500_000L
        const val OPUS_SEEK_PRE_ROLL_NANOS = 80_000_000L
        const val INPUT_TIMEOUT_US = 10_000L
        const val AUDIO_POLL_MILLIS = 10L
        const val BUFFER_TAIL_WAIT_NS = 500_000_000L
        // Holds a burst after a Wi-Fi gap (~4 s of AAC) instead of dropping it.
        const val MAX_QUEUED_PACKETS = 192
        const val MAX_REBUFFER_REPORTS = 5
        const val PREBUFFER_WRITE_CHUNK_BYTES = 2 * 1024
        const val STATS_TAG = "DiPlay-AudioStats"
        const val STATS_WINDOW_NS = 5_000_000_000L
        const val DECODED_BUFFER_LOG_INTERVAL = 50
        /** A blocking write that stalls this long would starve the decode loop. */
        const val BLOCKED_WRITE_MS = 100L
        /** Use PlaybackParams for pitch-preserving speed changes; see createTrack. */
        const val ENABLE_CLOCK_TRIM = true
        /**
         * How long one decoded frame may wait for room in a full track before it is dropped.
         *
         * An AAC frame is 1024 samples, 21.3 ms at 48 kHz; the old 20 ms deadline was shorter
         * than the time the track needs to make room for exactly one frame, so a full track
         * dropped the tail of every frame (field log 2026-10-22: unsentPcmBytes ~12 kB per 5 s,
         * heard as crackle). 30 ms covers one AAC frame plus the retry jitter; it is still far
         * below the 320-360 ms blocking write that used to starve the decode loop.
         */
        const val BLOCKING_WRITE_DEADLINE_NS = 30_000_000L
        /**
         * How long a guidance frame may wait. Prompts are short, so a dropped frame is heard as a
         * missing word; waiting this long costs nothing because navigation has its own track.
         */
        const val NAVIGATION_WRITE_DEADLINE_NS = 200_000_000L
        /** Wait between retries while a full track has no room; keeps the loop off the CPU. */
        const val MICRO_WAIT_NS = 1_000_000L
    }
}
