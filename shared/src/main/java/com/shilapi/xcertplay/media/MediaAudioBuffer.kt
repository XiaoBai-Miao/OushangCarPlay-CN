package com.shilapi.xcertplay.media

/**
 * Jitter buffer for streams mapped to the media channel. Wireless CarPlay delivers audio over the same Wi-Fi link as
 * video; radio gaps of several hundred milliseconds are normal, so music needs a buffer that
 * outlasts them. Calls, Siri and navigation prompts keep the small low-latency buffer.
 */
object MediaAudioBuffer {
    // Wi-Fi Direct on head units shows radio gaps of several hundred ms routinely and ~1.1 s
    // occasionally (measured maxGapMs=1114 with a 19:40 underrun). 300 ms + 200 ms headroom
    // was too shallow and rebuffered; 1000 ms + 200 ms outlasts the measured gaps.
    /**
     * Default jitter buffer for music, in milliseconds.
     *
     * 1000, not 500. The field comparison on the UNI-V is unambiguous: 500 ms recorded
     * `maxGapMs` of 500-760 ms (occasionally ~800), repeated underruns and rebuffers, while
     * 1000 ms is stable. The cost is that sound sits about a second behind the picture; the
     * presets stay available for a driver who prefers tighter lyrics (150/300/500) or a worse
     * link (1500).
     */
    const val DEFAULT_MILLIS = 1500
    /**
     * Selectable music buffers, smallest first. 150 ms is there for a driver who wants the lyrics
     * tight like 0.2.13 (which had no buffer at all) and accepts the extra stutter risk; 1500 ms is
     * for a link worse than the one we measured (~400 ms worst-case arrival gap).
     */
    // 2000/3000 are for a link whose measured gaps exceed 1.5 s (field logs 2026-11-16 show
    // 1.5 s+ RTP gaps). They cost more music latency but avoid a rebuffer/pause.
    val presets = listOf(150, 300, 500, 1000, 1500, 2000, 3000)
    // 500 used to be the default after a highway drive; repeated field logs on this head unit
    // showed 400-760 ms arrival gaps and rebuffers at 500, so 1000 is the default now. 500/300
    // remain for a genuinely clean link; raising the buffer is the fix for stutter, not lowering it.

    /**
     * Jitter buffer for short spoken prompts (navigation guidance, assistant).
     *
     * These used to take the low-latency plan, and the field log shows why that is wrong: the nav
     * channel's track holds only 342 ms (trackBufferFrames=16416 at 48 kHz) while radio arrival
     * gaps reach 208 ms, and the same session recorded underruns=+2 - one Wi-Fi gap drains the
     * prompt and the driver hears it stutter. 400 ms covers the measured gaps; it adds nothing
     * perceptible to a spoken prompt.
     *
     * Calls deliberately do NOT use this: a conversation needs the small low-latency buffer, so
     * [plan] keeps returning that when neither the media nor the prompt tier applies.
     */
    const val PROMPT_MILLIS = 400

    /**
     * Selectable navigation/assistant prompt buffers, in milliseconds of track capacity.
     * The start threshold is capacity minus the 200 ms burst headroom, so 600 ms keeps the
     * previous 400 ms start level while exposing the buffer size the user can reason about.
     *
     * 2026-12-10: default lowered 1500 → 500. A spoken prompt is time-critical (a 1.3 s start
     * level makes the driver miss an exit); 500 ms capacity = 300 ms start level, still above the
     * measured 208 ms arrival gaps. Wi-Fi Direct scans can cut a prompt short, which is preferable
     * to delaying every prompt by over a second.
     */
    const val DEFAULT_PROMPT_BUFFER_MILLIS = 500

    /**
     * Calls over Wi-Fi arrive in bursts about 60 ms apart, and the low-latency start level drains
     * after each burst. Only the first fill uses this; calls are not rebuffered after a gap.
     */
    const val WIRELESS_CALL_MILLIS = 120

    /** The call start level for a session: [WIRELESS_CALL_MILLIS] over Wi-Fi, 0 (low latency) over USB. */
    fun callMillis(wireless: Boolean): Int = if (wireless) WIRELESS_CALL_MILLIS else 0
    val promptPresets = listOf(400, 500, 600, 800, 1000, 1200, 1500, 2000)

    private const val HEADROOM_MILLIS = 200 // room above the start level so bursts after a gap fit
    /**
     * Extra AudioTrack capacity above the music start level. 200 ms was a hidden latency on
     * top of the configured buffer; 0 makes the track capacity equal the start threshold.
     * Calls keep the 200 ms headroom for their Wi-Fi burst.
     */
    private const val MEDIA_HEADROOM_MILLIS = 50
    private const val MIN_TRACK_BUFFER_BYTES = 16 * 1024
    private const val MIN_START_BUFFER_BYTES = 4 * 1024

    /**
     * 2026-11-22: 车载热点 / 现有 WiFi 回到 0.2.25 的默认缓冲（音乐 1000 / 语音 600）。
     * WiFi Direct 保持 1500 / 1500 —— 那条路 2026-11-16 记录到 1.5 s 的 RTP gap，需要更深。
     * 用户显式选过缓冲时一律尊重用户的选择。
     */
    const val LEGACY_DEFAULT_MILLIS = 1000
    const val LEGACY_DEFAULT_PROMPT_MILLIS = 600

    fun defaultMediaMillis(legacy: Boolean = AudioTrimPolicy.legacyBufferModel): Int =
        if (legacy) LEGACY_DEFAULT_MILLIS else DEFAULT_MILLIS

    fun defaultPromptMillis(legacy: Boolean = AudioTrimPolicy.legacyBufferModel): Int =
        if (legacy) LEGACY_DEFAULT_PROMPT_MILLIS else DEFAULT_PROMPT_BUFFER_MILLIS

    fun sanitize(millis: Int, legacy: Boolean = AudioTrimPolicy.legacyBufferModel): Int =
        millis.takeIf { it in presets } ?: defaultMediaMillis(legacy)

    fun sanitizePrompt(millis: Int, legacy: Boolean = AudioTrimPolicy.legacyBufferModel): Int =
        millis.takeIf { it in promptPresets } ?: defaultPromptMillis(legacy)

    data class Plan(val trackBufferBytes: Int, val startBytes: Int)

    /** AudioTrack capacity and the amount to queue before play() for one output stream. */
    fun plan(
        isMedia: Boolean,
        sampleRate: Int,
        channels: Int,
        minBufferBytes: Int,
        mediaMillis: Int,
        /** True for spoken prompts (navigation, assistant); false for calls, which need low latency. */
        prompt: Boolean = false,
        /** Prompt-track capacity; the start level is this minus the burst headroom. */
        promptBufferMillis: Int = DEFAULT_PROMPT_BUFFER_MILLIS,
        /** Call start level; 0 keeps the low-latency plan (see [WIRELESS_CALL_MILLIS]). */
        callMillis: Int = 0,
    ): Plan {
        val lowLatency = Plan(
            trackBufferBytes = maxOf(minBufferBytes * 4, MIN_TRACK_BUFFER_BYTES),
            startBytes = maxOf(minBufferBytes, MIN_START_BUFFER_BYTES),
        )
        if (!isMedia && !prompt) {
            if (callMillis <= 0) return lowLatency
            val callBytesPerSecond = sampleRate.toLong() * channels.coerceIn(1, 2) * 2
            return Plan(
                trackBufferBytes = maxOf(
                    (callBytesPerSecond * (callMillis + HEADROOM_MILLIS) / 1000).toInt(),
                    lowLatency.trackBufferBytes,
                ),
                startBytes = maxOf(
                    (callBytesPerSecond * callMillis / 1000).toInt(),
                    lowLatency.startBytes,
                ),
            )
        }
        val bytesPerSecond = sampleRate.toLong() * channels.coerceIn(1, 2) * 2
        val capacityMillis = if (isMedia) sanitize(mediaMillis) else sanitizePrompt(promptBufferMillis)
        val startMillis = if (isMedia) capacityMillis else
            (capacityMillis - HEADROOM_MILLIS).coerceAtLeast(HEADROOM_MILLIS)
        val trackMillis = if (isMedia) capacityMillis + MEDIA_HEADROOM_MILLIS else capacityMillis
        val start = (bytesPerSecond * startMillis / 1000).toInt()
        val capacity = (bytesPerSecond * trackMillis / 1000).toInt()
        return Plan(
            trackBufferBytes = maxOf(capacity, lowLatency.trackBufferBytes),
            startBytes = maxOf(start, lowLatency.startBytes),
        )
    }

    /**
     * The device may grant a smaller AudioTrack than requested. Writes block while the track is
     * paused and full, so the start level must stay below the real capacity or play() never runs.
     */
    fun startBytesFor(plannedStartBytes: Int, actualCapacityBytes: Int, writeChunkBytes: Int): Int {
        if (actualCapacityBytes <= 0) return plannedStartBytes
        return minOf(plannedStartBytes, actualCapacityBytes - writeChunkBytes).coerceAtLeast(writeChunkBytes)
    }
}
