package com.shilapi.xcertplay.airplay

/** Display insets in pixels, used for CarPlay viewArea and safeArea declarations. */
data class AirPlayInsets(
    val top: Int = 0,
    val bottom: Int = 0,
    val left: Int = 0,
    val right: Int = 0,
)

/**
 * A rectangle of the display's video stream that CarPlay can draw in, and optionally the edge for
 * its dock ([AirPlayInfoPlist.DOCK_EDGE_DRIVER_SIDE] or [AirPlayInfoPlist.DOCK_EDGE_BOTTOM];
 * null leaves it to the iPhone).
 *
 * Several areas of the same size that differ only in [dockEdge] are how the dock is moved without
 * reconnecting: the car switches between them with updateViewArea (see
 * [AirPlayInfoPlist.viewAreaCommand]).
 */
data class AirPlayViewArea(
    val width: Int,
    val height: Int,
    val originX: Int = 0,
    val originY: Int = 0,
    val dockEdge: Int? = null,
)

/** One display advertised to the phone in /info. */
data class AirPlayDisplayConfig(
    val widthPixels: Int,
    val heightPixels: Int,
    val widthPhysicalMm: Int? = null,
    val heightPhysicalMm: Int? = null,
    val fps: Int = 60,
    val primaryInputDevice: Int = 1,
    val viewArea: AirPlayInsets? = null,
    val safeArea: AirPlayInsets? = null,
    val safeAreaDrawOutside: Boolean? = null,
    val initialUrl: String? = null,
    /** Display feature bits; null keeps the main-screen default (high-fidelity touch and knobs). */
    val features: Int? = null,
    /**
     * The view areas CarPlay may use on this display, or null for the whole display as one area.
     * With several, the car moves CarPlay between them with updateViewArea, without reconnecting.
     */
    val viewAreas: List<AirPlayViewArea>? = null,
    /** The area CarPlay starts in, an index into [viewAreas]. */
    val initialViewArea: Int = 0,
    /** Oushang display setup flags (kept for BYD safe-area/corner-mask handling). */
    val mainDisplayCornerMasks: Boolean? = null,
    val mainDisplayDisableSafeArea: Boolean = false,
)

/** One OEM homescreen icon. */
data class AirPlayIcon(
    val widthPixels: Int,
    val heightPixels: Int,
    val data: ByteArray,
)

/** Immutable accessory configuration consumed by the AirPlay session server. */
data class AirPlayConfig(
    val deviceName: String,
    val deviceId: String,
    val btMac: String,
    val sourceVersion: String,
    val main: AirPlayDisplayConfig,
    val cluster: AirPlayDisplayConfig? = null,
    /**
     * A SECOND alt screen (WWDC19 instrument-cluster streams): the instruction-card display.
     * Advertised with its own UUID and type 111 like [cluster]; the phone then opens one 111
     * stream per display. Null keeps the single-cluster behaviour untouched.
     */
    val clusterCard: AirPlayDisplayConfig? = null,
    val rightHandDrive: Boolean = false,
    val port: Int = 7000,
    val entertainmentSampleRate: Int = 48000,
    val hevc: Boolean = false,
    val microphone: Boolean = false,
    /** USB 专用：通话输入把 OPUS 排在 PCM 前面（VoIP 在 USB 下走 LPCM 时对方听不到）。无线恒为 false。 */
    val preferOpusCallInput: Boolean = false,
    val manufacturer: String = "xcertplay",
    val model: String = "xcertplay",
    val oemLabel: String = "xcertplay",
    val icons: List<AirPlayIcon> = emptyList(),
    /** iOS 27 video in car (see [VideoInCar]); video plays only while [VideoInCar.allowed]. */
    val videoInCar: Boolean = false,
    /**
     * CarPlay's main buffered audio (WWDC23 "Enhanced buffering"): apps that support it send
     * music ahead of time over TCP, so short Wi-Fi gaps do not interrupt playback.
     */
    /** ★ v100 B561: `disableBluetooth` —— 让 iPhone 自己关闭蓝牙会话控制（非音频核心，保留比亚迪特性）。 */
    val disableBluetooth: Boolean = false,
    val mainBufferedAudio: Boolean = false,
    /** Output latency of the music path, advertised so the phone can schedule video to match. */
    val audioOutputLatencyMs: Int = 0,
)

internal val AirPlayConfig.bufferedAudioOutputEnabled: Boolean
    get() = mainBufferedAudio
