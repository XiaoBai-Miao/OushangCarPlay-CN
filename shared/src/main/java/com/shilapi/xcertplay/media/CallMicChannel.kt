package com.shilapi.xcertplay.media

/** Which channel of the car's microphone array the telephony uplink sends to the iPhone. */
object CallMicChannel {
    const val AUTO = 0
    const val LEFT = 1
    const val RIGHT = 2
    const val MIX = 3

    fun sanitize(value: Int): Int = value.coerceIn(AUTO, MIX)

    fun usesStereoCapture(value: Int): Boolean = value != AUTO
}
