
package pe.atena.mic

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File
import java.lang.ref.WeakReference
import java.text.Normalizer
import java.util.Locale

class WashAccessibilityService :
    AccessibilityService() {

    companion object {
        private const val CHATGPT =
            "com.openai.chatgpt"

        private var current =
            WeakReference<WashAccessibilityService>(
                null
            )

        fun requestOpenSdAndVoice(): Boolean {
            val service = current.get()
                ?: return false

            service.handler.post {
                service.beginNavigation()
            }

            return true
        }

        fun isChatGptForeground(): Boolean {
            val service = current.get()
                ?: return false

            return try {
                service.rootInActiveWindow
                    ?.packageName
                    ?.toString() == CHATGPT

            } catch (_: Exception) {
                false
            }
        }
    }

    private enum class Phase {
        FIND_ATENA,
        COUNTDOWN,
        VERIFY_CALL
    }

    private val handler =
        Handler(Looper.getMainLooper())

    private val prefs by lazy {
        getSharedPreferences(
            "atena",
            MODE_PRIVATE
        )
    }

    private val audio by lazy {
        getSystemService(
            AudioManager::class.java
        )
    }

    private val connectivity by lazy {
        getSystemService(
            ConnectivityManager::class.java
        )
    }

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsError = false
    private var player: MediaPlayer? = null
    private var expectedId: String? = null

    private var phase = Phase.FIND_ATENA
    private var navigating = false
    private var navId = 0

    private var started = 0L
    private var lastScan = 0L
    private var lastTap = 0L
    private var tries = 0
    private var callPressed = 0L
    private var lastNetwork = ""

    private var networkRegistered = false
    private var audioRegistered = false

    private val scan = Runnable {
        scanScreen()
    }

    private val networkCallback =
        object : ConnectivityManager.NetworkCallback() {

            override fun onAvailable(
                network: Network
            ) {
                logEvent(
                    "RED: conexión principal disponible"
                )
            }

            override fun onLost(
                network: Network
            ) {
                logEvent(
                    "RED: pérdida o cambio de ruta"
                )
            }

            override fun onCapabilitiesChanged(
                network: Network,
                caps: NetworkCapabilities
            ) {
                val kind = when {
                    caps.hasTransport(
                        NetworkCapabilities.TRANSPORT_CELLULAR
                    ) -> "MÓVIL"

                    caps.hasTransport(
                        NetworkCapabilities.TRANSPORT_WIFI
                    ) -> "WI-FI"

                    caps.hasTransport(
                        NetworkCapabilities.TRANSPORT_ETHERNET
                    ) -> "CABLE"

                    else -> "OTRA"
                }

                val validated = caps.hasCapability(
                    NetworkCapabilities
                        .NET_CAPABILITY_VALIDATED
                )

                val label =
                    "$kind / " +
                    if (validated) {
                        "Internet validado"
                    } else {
                        "Sin validación"
                    }

                if (label != lastNetwork) {
                    lastNetwork = label

                    logEvent(
                        "RED: $label"
                    )
                }
            }
        }

    private val audioCallback =
        object : AudioDeviceCallback() {

            override fun onAudioDevicesAdded(
                devices: Array<out AudioDeviceInfo>
            ) {
                val relevant = devices.filter {
                    isExternalAudio(it)
                }

                if (relevant.isNotEmpty()) {
                    logEvent(
                        "AUDIO: conectado " +
                        relevant.joinToString {
                            it.productName.toString()
                        }
                    )
                }
            }

            override fun onAudioDevicesRemoved(
                devices: Array<out AudioDeviceInfo>
            ) {
                val relevant = devices.filter {
                    isExternalAudio(it)
                }

                if (relevant.isNotEmpty()) {
                    logEvent(
                        "AUDIO: desconectado " +
                        relevant.joinToString {
                            it.productName.toString()
                        }
                    )
                }
            }
        }

    private fun isExternalAudio(
        device: AudioDeviceInfo
    ): Boolean {
        return device.type in setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET
        )
    }

    override fun onServiceConnected() {
        super.onServiceConnected()

        current = WeakReference(this)
        initTts()

        if (!networkRegistered) {
            try {
                connectivity.registerDefaultNetworkCallback(
                    networkCallback
                )
                networkRegistered = true
            } catch (e: Exception) {
                logEvent(
                    "Monitor de red no disponible: ${e.message}"
                )
            }
        }

        if (!audioRegistered) {
            try {
                audio.registerAudioDeviceCallback(
                    audioCallback,
                    handler
                )
                audioRegistered = true
            } catch (e: Exception) {
                logEvent(
                    "Monitor Bluetooth no disponible: ${e.message}"
                )
            }
        }

        logEvent(
            "Diagnóstico de red y Bluetooth ACTIVADO"
        )

        report(
            "Accesibilidad JARVIS conectada"
        )
    }

    private fun logEvent(
        message: String
    ) {
        val date =
            java.text.SimpleDateFormat(
                "HH:mm:ss",
                Locale.getDefault()
            ).format(java.util.Date())

        val stamp = "$date  $message"

        val history = prefs.getString(
            "jarvis_diagnostic_history",
            ""
        ).orEmpty()

        prefs.edit()
            .putString(
                "jarvis_diagnostic_history",
                (stamp + "\n" + history).take(4000)
            )
            .putString(
                "jarvis_last_diagnostic",
                stamp
            )
            .putString(
                "last_status",
                "• $stamp"
            )
            .apply()
    }

    private fun report(
        message: String
    ) {
        prefs.edit()
            .putString(
                "last_status",
                "• $message"
            )
            .apply()

        sendBroadcast(
            Intent(
                WashListenerService.ACTION_STATUS
            ).apply {
                setPackage(packageName)

                putExtra(
                    WashListenerService.EXTRA_MESSAGE,
                    message
                )
            }
        )
    }

    private fun beginNavigation() {
        navigating = false
        handler.removeCallbacks(scan)

        navId++

        tts?.stop()
        releasePlayer()
        expectedId = null

        WashListenerService
            .releaseForAtena()

        navigating = true
        phase = Phase.FIND_ATENA

        started = SystemClock.elapsedRealtime()
        lastTap = 0L
        tries = 0
        callPressed = 0L

        if (tts == null) {
            initTts()
        }

        if (
            chatRoot() == null &&
            !ChatOpener.open(this)
        ) {
            finish(
                "No se pudo abrir ChatGPT. " +
                    "Activa JARVIS de forma manual"
            )
            return
        }

        report(
            "ChatGPT solicitado; " +
                "JARVIS cedió micrófono"
        )

        schedule(900L)
    }

    private fun finish(
        message: String
    ) {
        navigating = false
        handler.removeCallbacks(scan)
        report(message)
    }

    private fun schedule(
        wait: Long
    ) {
        handler.removeCallbacks(scan)
        handler.postDelayed(scan, wait)
    }

    private fun chatRoot():
        AccessibilityNodeInfo? {

        val root = rootInActiveWindow

        if (
            root?.packageName?.toString() ==
            CHATGPT
        ) {
            return root
        }

        return windows.firstOrNull {
            it.isActive &&
                it.root?.packageName?.toString() ==
                CHATGPT
        }?.root
    }

    private fun screen(): Rect {
        return try {
            getSystemService(
                WindowManager::class.java
            ).maximumWindowMetrics.bounds

        } catch (_: Exception) {
            val display =
                resources.displayMetrics

            Rect(
                0,
                0,
                display.widthPixels,
                display.heightPixels
            )
        }
    }

    private fun normalize(
        text: CharSequence?
    ): String {
        return Normalizer.normalize(
            text?.toString()
                .orEmpty()
                .lowercase(Locale.ROOT),
            Normalizer.Form.NFD
        ).replace(
            Regex("\\p{Mn}+"),
            ""
        )
    }

    private fun labels(
        node: AccessibilityNodeInfo
    ): List<String> {
        return listOf(
            normalize(node.contentDescription),
            normalize(node.text),
            normalize(node.hintText)
        ).filter {
            it.isNotBlank()
        }
    }

    private fun find(
        root: AccessibilityNodeInfo,
        pred: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {

        val queue =
            ArrayDeque<AccessibilityNodeInfo>()

        queue.add(root)

        var checked = 0

        while (
            queue.isNotEmpty() &&
            checked++ < 700
        ) {
            val next = queue.removeFirst()

            if (
                next.isVisibleToUser &&
                pred(next)
            ) {
                return next
            }

            for (
                i in 0 until next.childCount
            ) {
                next.getChild(i)?.let(
                    queue::addLast
                )
            }
        }

        return null
    }

    private fun isAtena(
        root: AccessibilityNodeInfo
    ): Boolean {

        val h = screen().height()

        return find(root) { node ->

            val r = Rect().also {
                node.getBoundsInScreen(it)
            }

            labels(node).any {
                it.contains(
                    "envia un mensaje a atena"
                ) ||
                    it.contains(
                        "mensaje a atena"
                    ) ||
                    it.contains(
                        "message atena"
                    ) ||
                    (
                        it == "atena" &&
                        r.centerY() < h * 0.6f
                    )
            }
        } != null
    }

    private fun tap(
        x: Float,
        y: Float
    ): Boolean {
        val path = Path().apply {
            moveTo(x, y)
        }

        return dispatchGesture(
            GestureDescription.Builder()
                .addStroke(
                    GestureDescription.StrokeDescription(
                        path,
                        0L,
                        110L
                    )
                )
                .build(),
            null,
            null
        )
    }

    private fun click(
        node: AccessibilityNodeInfo
    ): Boolean {

        var n: AccessibilityNodeInfo? = node

        repeat(6) {
            val item = n ?: return@repeat

            if (
                item.isClickable &&
                item.isEnabled &&
                item.performAction(
                    AccessibilityNodeInfo.ACTION_CLICK
                )
            ) {
                return true
            }

            n = item.parent
        }

        val r = Rect().also {
            node.getBoundsInScreen(it)
        }

        return !r.isEmpty &&
            tap(
                r.exactCenterX(),
                r.exactCenterY()
            )
    }

    private fun tapAtena(
        root: AccessibilityNodeInfo
    ): Boolean {

        val s = screen()

        val target = find(root) { n ->

            val r = Rect().also {
                n.getBoundsInScreen(it)
            }

            r.centerX() in
                (s.width() * 0.35f).toInt()..
                (s.width() * 0.65f).toInt() &&
                r.centerY() >
                s.height() * 0.78f &&
                labels(n).any {
                    it == "atena" ||
                        it == "dot" ||
                        it.contains(
                            "asistente personal"
                        )
                }
        }

        if (
            target != null &&
            click(target)
        ) {
            return true
        }

        val offsets = floatArrayOf(
            0.903f,
            0.900f,
            0.894f
        )

        return tap(
            s.centerX().toFloat(),
            s.top +
                s.height() *
                offsets[
                    (tries - 1).coerceIn(0, 2)
                ]
        )
    }

    private fun tapCall(
        root: AccessibilityNodeInfo
    ): Boolean {

        val s = screen()

        val target = find(root) { n ->

            val r = Rect().also {
                n.getBoundsInScreen(it)
            }

            r.centerX() >
                s.width() * 0.70f &&
                r.centerY() <
                s.height() * 0.22f &&
                labels(n).any { text ->

                    text in setOf(
                        "call",
                        "phone",
                        "llamar",
                        "telefono",
                        "llamada"
                    ) ||
                        text.contains(
                            "llamar a atena"
                        ) ||
                        text.contains(
                            "start call"
                        ) ||
                        text.contains(
                            "iniciar llamada"
                        ) ||
                        text.contains(
                            "voice call"
                        )
                }
        }

        if (
            target != null &&
            click(target)
        ) {
            return true
        }

        return tap(
            s.left + s.width() * 0.90f,
            s.top + s.height() * 0.082f
        )
    }

    private fun voiceActive(
        root: AccessibilityNodeInfo
    ): Boolean {
        return find(root) { n ->

            labels(n).any { label ->

                listOf(
                    "colgar",
                    "finalizar llamada",
                    "terminar llamada",
                    "end call",
                    "hang up",
                    "leave call",
                    "mute microphone",
                    "silenciar microfono"
                ).any {
                    label.contains(it)
                }
            }
        } != null
    }

    private fun scanScreen() {

        if (!navigating) return

        val now =
            SystemClock.elapsedRealtime()

        lastScan = now

        if (
            now - started >
            35000L
        ) {
            finish(
                "Atena no respondió a la navegación; " +
                    "JARVIS queda detenido"
            )
            return
        }

        val root = chatRoot()

        if (root == null) {
            schedule(700L)
            return
        }

        when (phase) {

            Phase.FIND_ATENA -> {

                if (isAtena(root)) {
                    phase = Phase.COUNTDOWN

                    report(
                        "Atena confirmada; " +
                            "avisos Uno, Dos, Tres"
                    )

                    schedule(350L)

                } else if (
                    tries < 3 &&
                    (
                        lastTap == 0L ||
                        now - lastTap > 1900L
                    )
                ) {
                    tries++
                    lastTap = now

                    report(
                        "Buscando Atena: " +
                            "pulsación $tries/3"
                    )

                    tapAtena(root)
                    schedule(1200L)

                } else if (
                    tries >= 3 &&
                    now - lastTap > 2600L
                ) {
                    finish(
                        "No se confirmó Atena; " +
                            "JARVIS sigue sin micrófono"
                    )

                } else {
                    schedule(500L)
                }
            }

            Phase.COUNTDOWN -> {

                when {
                    !isAtena(root) -> {
                        finish(
                            "La pantalla salió de Atena"
                        )
                    }

                    ttsError -> {
                        finish(
                            "Motor de avisos TTS no disponible"
                        )
                    }

                    !ttsReady -> {
                        schedule(350L)
                    }

                    expectedId == null -> {
                        synth(1)
                    }
                }
            }

            Phase.VERIFY_CALL -> {

                if (voiceActive(root)) {
                    finish(
                        "Atena está en llamada; " +
                            "JARVIS no escucha"
                    )

                } else if (
                    !isAtena(root) &&
                    now - callPressed > 1500L
                ) {
                    finish(
                        "ChatGPT cambió de pantalla; " +
                            "JARVIS no escucha"
                    )

                } else if (
                    now - callPressed > 9500L
                ) {
                    finish(
                        "Llamada no confirmada; " +
                            "JARVIS permanece detenido"
                    )

                } else {
                    schedule(750L)
                }
            }
        }
    }

    private fun initTts() {

        if (tts != null) return

        ttsReady = false
        ttsError = false

        tts = TextToSpeech(
            applicationContext
        ) { status ->

            handler.post {
                val engine =
                    tts ?: return@post

                if (
                    status !=
                    TextToSpeech.SUCCESS
                ) {
                    ttsError = true
                    return@post
                }

                val result = engine.setLanguage(
                    Locale("es", "PE")
                )

                if (
                    result ==
                    TextToSpeech.LANG_MISSING_DATA ||
                    result ==
                    TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    engine.setLanguage(
                        Locale("es")
                    )
                }

                engine.setSpeechRate(0.85f)

                engine.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(
                            AudioAttributes.USAGE_MEDIA
                        )
                        .setContentType(
                            AudioAttributes
                                .CONTENT_TYPE_SPEECH
                        )
                        .build()
                )

                engine.setOnUtteranceProgressListener(
                    object :
                        UtteranceProgressListener() {

                        override fun onStart(
                            utteranceId: String?
                        ) = Unit

                        override fun onDone(
                            utteranceId: String?
                        ) {
                            if (
                                utteranceId != null
                            ) {
                                handler.post {
                                    play(utteranceId)
                                }
                            }
                        }

                        @Deprecated("Legacy")
                        override fun onError(
                            utteranceId: String?
                        ) {
                            handler.post {
                                if (
                                    navigating &&
                                    utteranceId ==
                                    expectedId
                                ) {
                                    finish(
                                        "Falló la síntesis de un aviso"
                                    )
                                }
                            }
                        }
                    }
                )

                ttsReady = true

                if (navigating) {
                    schedule(180L)
                }
            }
        }
    }

    private fun synth(
        number: Int
    ) {
        val id =
            "atena_${navId}_$number"

        expectedId = id

        val word = when (number) {
            1 -> "Uno"
            2 -> "Dos"
            else -> "Tres"
        }

        val file = File(
            cacheDir,
            "$id.wav"
        )

        if (
            tts?.synthesizeToFile(
                word,
                Bundle(),
                file,
                id
            ) != TextToSpeech.SUCCESS
        ) {
            finish(
                "No se pudo preparar el aviso $word"
            )
        }
    }

    private fun bluetoothOutput():
        AudioDeviceInfo? {

        return try {
            val outs = audio.getDevices(
                AudioManager.GET_DEVICES_OUTPUTS
            )

            val types = listOf(
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            )

            types.firstNotNullOfOrNull { type ->
                outs.firstOrNull {
                    it.type == type
                }
            }

        } catch (_: Exception) {
            null
        }
    }

    private fun play(
        id: String
    ) {
        if (
            !navigating ||
            id != expectedId
        ) {
            return
        }

        val file = File(
            cacheDir,
            "$id.wav"
        )

        if (
            !file.exists() ||
            file.length() == 0L
        ) {
            finish(
                "No se generó el audio del aviso"
            )
            return
        }

        releasePlayer()

        val mp = MediaPlayer()
        player = mp

        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(
                        AudioAttributes.USAGE_MEDIA
                    )
                    .setContentType(
                        AudioAttributes
                            .CONTENT_TYPE_SPEECH
                    )
                    .build()
            )

            mp.setDataSource(
                file.absolutePath
            )

            bluetoothOutput()?.let { device ->

                if (
                    !mp.setPreferredDevice(device)
                ) {
                    logEvent(
                        "AUDIO: Android rechazó Bluetooth; " +
                            "usa ruta predeterminada"
                    )
                }
            }

            mp.setOnCompletionListener {
                releasePlayer()

                file.delete()

                numberCompleted(id)
            }

            mp.setOnErrorListener {
                _, _, _ ->

                releasePlayer()

                finish(
                    "No se pudo reproducir el aviso"
                )

                true
            }

            mp.setOnPreparedListener {
                it.start()
            }

            mp.prepareAsync()

        } catch (e: Exception) {
            releasePlayer()

            finish(
                "Reproducción de avisos: " +
                    "${e.message}"
            )
        }
    }

    private fun numberCompleted(
        id: String
    ) {
        if (
            !navigating ||
            id != expectedId
        ) {
            return
        }

        when (
            id.substringAfterLast('_')
                .toIntOrNull()
        ) {
            1 -> synth(2)

            2 -> synth(3)

            3 -> {
                expectedId = null

                val root = chatRoot()

                if (
                    root == null ||
                    !isAtena(root)
                ) {
                    finish(
                        "Atena no visible " +
                            "después del contador"
                    )
                    return
                }

                if (!tapCall(root)) {
                    finish(
                        "Android no aceptó " +
                            "el toque de llamada"
                    )
                    return
                }

                callPressed =
                    SystemClock.elapsedRealtime()

                phase = Phase.VERIFY_CALL

                report(
                    "Llamada solicitada; " +
                        "micrófono exclusivo de ChatGPT"
                )

                schedule(1200L)
            }
        }
    }

    private fun releasePlayer() {
        try {
            player?.release()
        } catch (_: Exception) {}

        player = null
    }

    override fun onAccessibilityEvent(
        event: AccessibilityEvent?
    ) {
        if (
            event?.packageName?.toString() !=
            CHATGPT
        ) {
            return
        }

        if (
            event.eventType !in setOf(
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                AccessibilityEvent.TYPE_VIEW_SCROLLED
            )
        ) {
            return
        }

        WashListenerService
            .releaseForAtena()

        if (
            navigating &&
            SystemClock.elapsedRealtime() -
                lastScan > 300L
        ) {
            schedule(350L)
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {

        handler.removeCallbacks(scan)

        if (networkRegistered) {
            try {
                connectivity.unregisterNetworkCallback(
                    networkCallback
                )
            } catch (_: Exception) {}
        }

        if (audioRegistered) {
            try {
                audio.unregisterAudioDeviceCallback(
                    audioCallback
                )
            } catch (_: Exception) {}
        }

        tts?.stop()
        tts?.shutdown()

        releasePlayer()

        if (current.get() === this) {
            current.clear()
        }

        super.onDestroy()
    }
}
