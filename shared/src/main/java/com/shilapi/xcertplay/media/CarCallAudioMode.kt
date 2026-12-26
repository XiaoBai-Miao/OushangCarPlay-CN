package com.shilapi.xcertplay.media

import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import android.media.AudioManager
import android.util.Log

/**
 * Puts a CarPlay call on the same audio mode (and, best effort, the same car "phone mic mode") the
 * car's own Bluetooth phone app uses.
 *
 * Two separate things are needed for the car to treat our call as a phone call:
 *
 * 1. `AudioManager.mode = MODE_IN_CALL`. The native phone UI (IncallCommonService/PhoneWindowManager)
 *    runs its calls in MODE_IN_CALL, while a plain AudioTrack/AudioRecord pair only asks for
 *    MODE_IN_COMMUNICATION. A vendor audio HAL keys its voice processing - and, on this head unit,
 *    the packet that tells the MCU to switch the microphone array into call mode - on that mode.
 *    This part needs no car service, so it is applied unconditionally and never skipped.
 * 2. `CarAudioManager.setMicMode(1)`, exactly like the native phone app. On this ROM that applies the
 *    MCU DSP "phone" sound field (front-right balance) and records the mic mode the service reports
 *    back; on other amplifiers it can be a real microphone-array switch. It needs the
 *    `android.car.permission.CAR_AUDIO_VOLUME` permission and a connected car service, so it is
 *    attempted asynchronously and its failure never blocks the call.
 *
 * Everything the car answers is written to the diagnostic report, so a field log shows which stage
 * worked.
 */
object CarCallAudioMode {
    private const val TAG = "DiPlay-CarCallAudio"
    private const val MIC_MODE_NORMAL = 0
    private const val MIC_MODE_CALL = 1

    private var car: Any? = null
    private var audioManager: Any? = null
    private var setMicMode: java.lang.reflect.Method? = null
    private var getMicMode: java.lang.reflect.Method? = null

    /** Set once the reflection path has been resolved or definitively failed, so it retries once. */
    @Volatile private var attachAttempted = false
    @Volatile private var attached = false
    @Volatile private var attaching = false
    @Volatile private var micModeApplied = false
    /** Set only when this class itself put the head unit into MODE_IN_CALL. */
    @Volatile private var modeAppliedByUs = false
    /** Voice-communication focus request that makes the head unit treat CarPlay's call as a call. */
    @Volatile private var callFocusRequest: Any? = null
    private var attachThread: Thread? = null

    @Volatile private var report: ((String) -> Unit)? = null

    private fun say(line: String) {
        Log.i(TAG, line)
        report?.invoke(line)
    }

    private fun attach(context: Context, reporter: ((String) -> Unit)?): Boolean {
        if (attached) return true
        if (setMicMode != null) return true
        report = reporter ?: report
        val app = context.applicationContext
        val carClass = runCatching { Class.forName("android.car.Car") }.getOrElse { error ->
            reporter?.invoke("CarCallAudioMode: android.car.Car missing ${error.javaClass.simpleName}")
            return false
        }
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        val created = runCatching {
            // This firmware exposes only createCar(Context, ServiceConnection) and
            // createCar(Context, ServiceConnection, Handler); the one-argument overload does
            // not exist, which is why the first probe always said "unavailable".
            val method = carClass.methods.firstOrNull {
                it.name == "createCar" && it.parameterTypes.size == 2 &&
                    it.parameterTypes[0] == Context::class.java &&
                    it.parameterTypes[1] == ServiceConnection::class.java
            } ?: carClass.methods.firstOrNull {
                it.name == "createCar" && it.parameterTypes.size == 3 &&
                    it.parameterTypes[0] == Context::class.java &&
                    it.parameterTypes[1] == ServiceConnection::class.java
            }
            if (method == null) {
                val methods = carClass.methods.filter { it.name == "createCar" }
                    .joinToString(";") { it.parameterTypes.joinToString(",") { type -> type.simpleName } }
                throw NoSuchMethodException("signatures=[$methods]")
            }
            if (method.parameterTypes.size == 2) {
                method.invoke(null, app, connection)
            } else {
                method.invoke(null, app, connection, android.os.Handler(android.os.Looper.getMainLooper()))
            }
        }.getOrElse { error ->
            reporter?.invoke(
                "CarCallAudioMode: createCar failed ${error.javaClass.simpleName}: ${error.message}",
            )
            return false
        } ?: run {
            reporter?.invoke("CarCallAudioMode: createCar returned null")
            return false
        }
        // Car.createCar is asynchronous: getCarManager can return null for the first few
        // hundred milliseconds. Retry, but never on the audio path (see enter()).
        var manager: Any? = null
        var lastError = "manager null"
        for (attempt in 0 until 15) {
            manager = runCatching {
                carClass.getMethod("getCarManager", String::class.java).invoke(created, "audio")
            }.getOrElse { error ->
                lastError = "${error.javaClass.simpleName}: ${error.message}"
                null
            }
            if (manager != null) break
            Thread.sleep(100L)
        }
        if (manager == null) {
            reporter?.invoke("CarCallAudioMode: getCarManager(audio) unavailable ($lastError)")
            runCatching { carClass.getMethod("disconnect").invoke(created) }
            return false
        }
        val setter = runCatching {
            manager.javaClass.getMethod("setMicMode", Int::class.javaPrimitiveType)
        }.getOrElse { error ->
            val methods = manager.javaClass.methods.filter { it.name.contains("MicMode") }
                .joinToString(";") { it.name }
            reporter?.invoke(
                "CarCallAudioMode: setMicMode missing ${error.javaClass.simpleName}; methods=[$methods]",
            )
            runCatching { carClass.getMethod("disconnect").invoke(created) }
            return false
        }
        val getter = runCatching { manager.javaClass.getMethod("getMicMode") }.getOrNull()
        car = created
        audioManager = manager
        setMicMode = setter
        getMicMode = getter
        attached = true
        reporter?.invoke(
            "CarCallAudioMode: car audio manager ready (${manager.javaClass.name}) " +
                "getMicMode=${if (getter != null) "yes" else "no"}",
        )
        return true
    }

    /** Resolves the car audio manager off the audio thread, once per process. */
    private fun attachInBackground(context: Context) {
        if (attached || attaching) return
        attaching = true
        attachThread = Thread({
            try {
                attach(context, report)
            } catch (error: Exception) {
                report?.invoke("CarCallAudioMode: attach failed ${error.javaClass.simpleName}")
            } finally {
                attachAttempted = true
                attaching = false
            }
        }, "diplay-car-audio-attach").apply {
            isDaemon = true
            start()
        }
    }

    /** Startup probe: reports the exact CarAudioManager stage without needing a call. */
    fun probe(context: Context?, reporter: ((String) -> Unit)?) {
        val app = context?.applicationContext ?: return
        report = reporter ?: report
        val ok = attach(app, reporter)
        attachAttempted = true
        reporter?.invoke("CarCallAudioMode: startup probe attach=$ok")
    }

    /**
     * Switches the session to the car's call mode. Returns true when the car mic mode was applied.
     *
     * The audio mode is set first and is never gated on the car service: it is the change most
     * likely to make the head unit's voice processing (and its echo cancellation) run at all.
     *
     * [useCarCallMode] is false while DiPlay cancels echo in software: the car's own phone path
     * and a software canceller must not run at the same time, and on this head unit the software
     * canceller is the one the working reference app relies on.
     */
    fun enter(
        context: Context?,
        systemAudio: AudioManager?,
        reporter: ((String) -> Unit)?,
        useCarCallMode: Boolean = true,
        /** 仅 USB：车机蓝牙关闭时强制打开车机通话模式；无线保持原来的跳过行为。 */
        wired: Boolean = true,
    ): Boolean {
        report = reporter ?: report
        val app = context?.applicationContext ?: return false
        // Independent of the car's own mic mode, and of the software echo canceller: with the
        // car's Bluetooth phone path off nothing else tells the head unit that a call is up, so
        // its volume keys stay on media and the call volume cannot be changed (2026-11-29).
        requestCallFocus(app, systemAudio)
        // 软件回声消除开启时，原本会完全跳过车机的通话模式。但实车反馈：**车机蓝牙关闭 + USB 连接**
        // 时对方听不到声音——因为车机自己的通话通道没被打开，麦克风阵列停在媒体模式。所以改成：
        // 车机蓝牙关着（= 车机不接管通话）就一定要把通话模式打上，哪怕我们自己的 AEC 也开着；
        // 车机蓝牙开着才让位给车机自己的通话路径（避免双重 AEC）。
        val carOwnsCall = carBluetoothOn(app)
        // 无线会话保持原行为：软件 AEC 开着就完全跳过车机通话模式（Wi-Fi Direct/热点已验证正常，不能动）。
        if (!useCarCallMode && (carOwnsCall || !wired)) {
            say("CarCallAudioMode: skipped, DiPlay software echo cancellation is on and car Bluetooth owns the call")
            return false
        }
        if (!useCarCallMode) {
            say("CarCallAudioMode: car Bluetooth is off; applying the car call mode anyway so the microphone is routed")
        }

        val audioModeBefore = runCatching { systemAudio?.mode }.getOrNull()
        // The car's native phone path runs in MODE_IN_CALL, not MODE_IN_COMMUNICATION.
        if (systemAudio != null && systemAudio.mode != AudioManager.MODE_IN_CALL) {
            val applied = runCatching {
                systemAudio.mode = AudioManager.MODE_IN_CALL
                // A vendor AudioService can silently keep the previous mode; only what it reports
                // back counts, otherwise the diagnostic line claims a mode that never took effect.
                val took = systemAudio.mode == AudioManager.MODE_IN_CALL
                modeAppliedByUs = took
                took
            }.getOrElse { error ->
                runCatching { systemAudio.mode = AudioManager.MODE_IN_COMMUNICATION }
                say(
                    "CarCallAudioMode: MODE_IN_CALL refused ${error.javaClass.simpleName}, " +
                        "kept MODE_IN_COMMUNICATION",
                )
                false
            }
            say(
                "CarCallAudioMode: audioMode $audioModeBefore -> ${runCatching { systemAudio.mode }.getOrNull()}" +
                    " (MODE_IN_CALL ${if (applied) "applied" else "rejected"})",
            )
        } else {
            say("CarCallAudioMode: audioMode already ${runCatching { systemAudio?.mode }.getOrNull()}")
        }

        // The car manager is resolved in the background on first use; a call that starts before it
        // is ready simply runs without it instead of delaying the microphone by two seconds.
        if (!attached && !attaching) attachInBackground(app)
        if (!attached) {
            if (!attachAttempted) {
                say("CarCallAudioMode: audio mode applied, car mic mode still resolving")
            } else {
                say("CarCallAudioMode: audio mode applied, car mic mode unavailable")
            }
            return false
        }
        return runCatching {
            val before = getMicMode?.invoke(audioManager)
            setMicMode?.invoke(audioManager, MIC_MODE_CALL)
            val after = getMicMode?.invoke(audioManager)
            micModeApplied = true
            say("CarCallAudioMode: micMode $before -> $after")
            true
        }.getOrElse { error ->
            say("CarCallAudioMode: setMicMode failed ${error.javaClass.simpleName}: ${error.message}")
            false
        }
    }

    /** True when the car's own Bluetooth stack is up, i.e. the head unit owns the call itself. */
    private fun carBluetoothOn(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        manager?.adapter?.isEnabled == true
    }.getOrDefault(false)

    /**
     * Asks for a call audio focus so the head unit switches its volume keys to the call channel.
     *
     * With the car's Bluetooth off (DiPlay's auto-Bluetooth path), nothing announces a CarPlay call
     * to the head unit's own CarAudioService: the wheel volume keys keep adjusting media, and the
     * call volume cannot be changed at all (field report 2026-11-29: adjustable with Bluetooth on,
     * no response with Bluetooth off). CarService's focus policy keys its in-call state - and the
     * volume-key target - on a USAGE_VOICE_COMMUNICATION focus request, which is what the native
     * phone app produces. Skipped while the car's Bluetooth is on, because then the head unit's own
     * phone path already owns the call.
     */
    private fun requestCallFocus(context: Context, systemAudio: AudioManager?) {
        if (systemAudio == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (callFocusRequest != null) return
        if (carBluetoothOn(context)) {
            say("CarCallAudioMode: car Bluetooth audio is on; head unit owns the call, no call focus")
            return
        }
        val attributes = android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val request = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .build()
        val result = runCatching { systemAudio.requestAudioFocus(request) }.getOrElse { error ->
            say("CarCallAudioMode: call focus request failed ${error.javaClass.simpleName}")
            return
        }
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            callFocusRequest = request
            say(
                "CarCallAudioMode: call focus granted (VOICE_COMMUNICATION); " +
                    "head unit should move the volume keys to the call channel",
            )
        } else {
            say("CarCallAudioMode: call focus denied result=$result")
        }
    }

    private fun abandonCallFocus(systemAudio: AudioManager?) {
        val request = callFocusRequest ?: return
        callFocusRequest = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                systemAudio?.abandonAudioFocusRequest(request as android.media.AudioFocusRequest)
            }
        }
        say("CarCallAudioMode: call focus released")
    }

    fun leave(systemAudio: AudioManager?, reporter: ((String) -> Unit)?) {
        report = reporter ?: report
        // Released first: the focus request is what makes the head unit treat the stream as a call
        // while the car's own Bluetooth phone path is off, so it must not outlive the call.
        abandonCallFocus(systemAudio)
        // Never let the car stay in the call mode after a CarPlay call: this mode is global and a
        // head unit that keeps it would route the next music stream to the call path. The sink
        // restores its own saved mode right after this, and this is the safety net under it.
        if (modeAppliedByUs) {
            modeAppliedByUs = false
            if (systemAudio != null) {
                runCatching {
                    if (systemAudio.mode == AudioManager.MODE_IN_CALL) {
                        systemAudio.mode = AudioManager.MODE_NORMAL
                        say("CarCallAudioMode: audioMode MODE_IN_CALL -> MODE_NORMAL")
                    }
                }
            }
        }
        if (!micModeApplied) return
        micModeApplied = false
        runCatching {
            setMicMode?.invoke(audioManager, MIC_MODE_NORMAL)
            say("CarCallAudioMode: micMode restored to ${getMicMode?.invoke(audioManager)}")
        }.onFailure { error ->
            say("CarCallAudioMode: micMode restore failed ${error.javaClass.simpleName}")
        }
    }
}
