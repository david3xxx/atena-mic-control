
package pe.atena.mic

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import java.lang.ref.WeakReference
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class WashListenerService : Service() {

    companion object {
        const val ACTION_START = "pe.atena.wash.START"
        const val ACTION_STOP = "pe.atena.wash.STOP"
        const val ACTION_REARM = "pe.atena.wash.REARM"
        const val ACTION_OPEN = "pe.atena.wash.OPEN"
        const val ACTION_STATUS = "pe.atena.wash.STATUS"
        const val ACTION_METER = "pe.atena.wash.METER"

        const val EXTRA_MODE = "mode"
        const val EXTRA_INPUT_ID = "input_id"
        const val EXTRA_MESSAGE = "message"
        const val EXTRA_LEVEL = "level"
        const val EXTRA_SOURCE = "source"

        const val MODE_MONITOR = "monitor"
        const val MODE_LOCAL = "local"
        const val MODE_COMPATIBLE = "compatible"

        private const val CHANNEL = "jarvis_v18"
        private const val NOTIFICATION_ID = 313

        private var current =
            WeakReference<WashListenerService>(null)

        fun openFromMenuIfRunning(): Boolean {
            val service = current.get() ?: return false
            if (!service.active) return false

            service.handler.post {
                service.openChatGPT()
            }
            return true
        }

        // Compatibilidad con versiones anteriores.
        fun isWaitingForChat(): Boolean = false

        // Nunca reactivar solo porque aparezca
        // el cuadro de escritura de ChatGPT.
        fun rearmAfterChatLeft() = Unit

        fun releaseForAtena() {
            current.get()?.let { service ->
                if (
                    Looper.myLooper() ==
                    Looper.getMainLooper()
                ) {
                    service.stopForVoice()
                } else {
                    service.handler.post {
                        service.stopForVoice()
                    }
                }
            }
        }
    }

    private val handler =
        Handler(Looper.getMainLooper())

    private lateinit var audio: AudioManager

    private var recognizer: SpeechRecognizer? = null
    private var record: AudioRecord? = null
    private var meterThread: Thread? = null
    private var exitTts: TextToSpeech? = null

    private var active = false
    private var monitoring = false
    private var pausedForChat = false
    private var speakingExit = false

    private var generation = 0
    private var mode = MODE_COMPATIBLE
    private var inputId = -1
    private var consecutiveErrors = 0
    private var partialOpens = 0
    private var lastPartialAt = 0L

    private val restart = Runnable {
        if (canListen()) {
            startRecognition()
        }
    }

    private val watchdog = Runnable {
        if (canListen()) {
            report(
                "Reconocedor sin respuesta; " +
                    "recuperación controlada"
            )
            nextRecognition(2500L, true)
        }
    }

    override fun onCreate() {
        super.onCreate()

        current = WeakReference(this)

        audio = getSystemService(
            AudioManager::class.java
        )

        getSystemService(
            NotificationManager::class.java
        ).createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                "JARVIS · Escucha",
                NotificationManager.IMPORTANCE_LOW
            )
        )
    }

    private fun notification(
        message: String
    ): Notification {
        val open = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or
                PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stop = PendingIntent.getService(
            this,
            2,
            Intent(
                this,
                WashListenerService::class.java
            ).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_IMMUTABLE or
                PendingIntent.FLAG_UPDATE_CURRENT
        )

        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(
                android.R.drawable.ic_btn_speak_now
            )
            .setContentTitle("JARVIS")
            .setContentText(message)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    null,
                    "DETENER",
                    stop
                ).build()
            )
            .build()
    }

    private fun notifyStatus(
        message: String
    ) {
        getSystemService(
            NotificationManager::class.java
        ).notify(
            NOTIFICATION_ID,
            notification(message)
        )
    }

    private fun report(message: String) {
        getSharedPreferences(
            "atena",
            MODE_PRIVATE
        ).edit()
            .putString(
                "last_status",
                "• $message"
            )
            .putLong(
                "jarvis_last_status_at",
                System.currentTimeMillis()
            )
            .apply()

        sendBroadcast(
            Intent(ACTION_STATUS).apply {
                setPackage(packageName)
                putExtra(
                    EXTRA_MESSAGE,
                    message
                )
            }
        )
    }

    private fun reportLevel(
        value: Int,
        route: String
    ) {
        sendBroadcast(
            Intent(ACTION_METER).apply {
                setPackage(packageName)
                putExtra(
                    EXTRA_LEVEL,
                    value.coerceIn(0, 100)
                )
                putExtra(
                    EXTRA_SOURCE,
                    route
                )
            }
        )
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        when (intent?.action) {

            ACTION_STOP -> {
                stopListening(
                    "JARVIS detenida"
                )
            }

            ACTION_OPEN -> {
                openChatGPT()
            }

            ACTION_REARM, ACTION_START -> {

                if (
                    checkSelfPermission(
                        Manifest.permission.RECORD_AUDIO
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    report(
                        "Falta permiso del micrófono"
                    )
                    stopSelf()
                    return START_NOT_STICKY
                }

                if (
                    WashAccessibilityService
                        .isChatGptForeground()
                ) {
                    report(
                        "JARVIS no toma el micrófono " +
                            "mientras ChatGPT está visible"
                    )
                    stopSelf()
                    return START_NOT_STICKY
                }

                endCapture()

                active = true
                pausedForChat = false
                speakingExit = false

                monitoring =
                    intent.action == ACTION_START &&
                    intent.getStringExtra(
                        EXTRA_MODE
                    ) == MODE_MONITOR

                mode = intent.getStringExtra(
                    EXTRA_MODE
                ) ?: getSharedPreferences(
                    "atena",
                    MODE_PRIVATE
                ).getString(
                    "wash_last_mode",
                    MODE_COMPATIBLE
                ) ?: MODE_COMPATIBLE

                inputId = intent.getIntExtra(
                    EXTRA_INPUT_ID,
                    getSharedPreferences(
                        "atena",
                        MODE_PRIVATE
                    ).getInt(
                        "wash_input_id",
                        -1
                    )
                )

                consecutiveErrors = 0

                getSharedPreferences(
                    "atena",
                    MODE_PRIVATE
                ).edit()
                    .putBoolean(
                        "wash_should_listen",
                        !monitoring
                    )
                    .putString(
                        "wash_last_mode",
                        mode
                    )
                    .putInt(
                        "wash_input_id",
                        inputId
                    )
                    .apply()

                try {
                    startForeground(
                        NOTIFICATION_ID,
                        notification(
                            if (monitoring) {
                                "Prueba de micrófono"
                            } else {
                                "Escuchando «Vamos»"
                            }
                        ),
                        ServiceInfo
                            .FOREGROUND_SERVICE_TYPE_MICROPHONE
                    )

                } catch (e: Exception) {
                    report(
                        "Android impidió iniciar escucha: " +
                            "${e.message}"
                    )
                    active = false
                    stopSelf()
                    return START_NOT_STICKY
                }

                if (monitoring) {
                    startMeter()
                } else {
                    startRecognition()
                }
            }

            null -> {

                val saved = getSharedPreferences(
                    "atena",
                    MODE_PRIVATE
                )

                if (
                    !saved.getBoolean(
                        "wash_should_listen",
                        false
                    ) ||
                    WashAccessibilityService
                        .isChatGptForeground()
                ) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                active = true
                monitoring = false
                pausedForChat = false
                speakingExit = false

                mode = saved.getString(
                    "wash_last_mode",
                    MODE_COMPATIBLE
                ) ?: MODE_COMPATIBLE

                inputId = saved.getInt(
                    "wash_input_id",
                    -1
                )

                try {
                    startForeground(
                        NOTIFICATION_ID,
                        notification(
                            "Recuperando escucha «Vamos»"
                        ),
                        ServiceInfo
                            .FOREGROUND_SERVICE_TYPE_MICROPHONE
                    )

                    startRecognition()

                } catch (e: Exception) {
                    report(
                        "Recuperación de JARVIS " +
                            "bloqueada: ${e.message}"
                    )
                    active = false
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
        }

        return if (active && !monitoring) {
            START_STICKY
        } else {
            START_NOT_STICKY
        }
    }

    private fun canListen(): Boolean {
        return active &&
            !monitoring &&
            !pausedForChat &&
            !speakingExit
    }

    private fun endCapture() {
        generation++

        handler.removeCallbacks(restart)
        handler.removeCallbacks(watchdog)

        recognizer?.let {
            try {
                it.cancel()
            } catch (_: Exception) {}

            try {
                it.destroy()
            } catch (_: Exception) {}
        }

        recognizer = null

        record?.let {
            try {
                it.stop()
            } catch (_: Exception) {}

            try {
                it.release()
            } catch (_: Exception) {}
        }

        record = null

        meterThread?.interrupt()
        meterThread = null
    }

    private fun nextRecognition(
        delay: Long,
        error: Boolean
    ) {
        if (error) {
            consecutiveErrors++
        }

        endCapture()

        if (!canListen()) return

        if (consecutiveErrors >= 8) {
            report(
                "Reconocedor con errores repetidos; " +
                    "pausa de recuperación"
            )

            handler.postDelayed(
                restart,
                12000L
            )
        } else {
            handler.postDelayed(
                restart,
                delay
            )
        }
    }

    private fun startRecognition() {

        if (!canListen()) return

        if (
            WashAccessibilityService
                .isChatGptForeground()
        ) {
            stopForVoice()
            return
        }

        endCapture()
        partialOpens = 0

        if (
            !SpeechRecognizer.isRecognitionAvailable(
                this
            )
        ) {
            report(
                "Servicio de reconocimiento " +
                    "de Android no disponible"
            )
            nextRecognition(15000L, true)
            return
        }

        if (
            mode == MODE_LOCAL &&
            !SpeechRecognizer
                .isOnDeviceRecognitionAvailable(this)
        ) {
            mode = MODE_COMPATIBLE
            report(
                "Motor local no disponible; " +
                    "motor compatible"
            )
        }

        val session = generation

        try {
            val engine =
                if (mode == MODE_LOCAL) {
                    SpeechRecognizer
                        .createOnDeviceSpeechRecognizer(
                            this
                        )
                } else {
                    SpeechRecognizer
                        .createSpeechRecognizer(this)
                }

            recognizer = engine

            engine.setRecognitionListener(
                object : RecognitionListener {

                    override fun onReadyForSpeech(
                        params: Bundle?
                    ) {
                        if (isCurrent(session)) {
                            notifyStatus(
                                "Escuchando «Vamos»"
                            )
                        }
                    }

                    override fun onBeginningOfSpeech() = Unit

                    override fun onRmsChanged(
                        rmsdB: Float
                    ) = Unit

                    override fun onBufferReceived(
                        buffer: ByteArray?
                    ) = Unit

                    override fun onEndOfSpeech() = Unit

                    override fun onPartialResults(
                        partialResults: Bundle?
                    ) {
                        if (!isCurrent(session)) return

                        val words = partialResults
                            ?.getStringArrayList(
                                SpeechRecognizer
                                    .RESULTS_RECOGNITION
                            ).orEmpty()

                        val command =
                            JarvisCommands.parse(words)

                        if (
                            command ==
                            JarvisCommands.Command.Open
                        ) {
                            val now =
                                SystemClock.elapsedRealtime()

                            if (
                                now - lastPartialAt >
                                3000L
                            ) {
                                partialOpens = 0
                            }

                            lastPartialAt = now
                            partialOpens++

                            if (partialOpens >= 2) {
                                openChatGPT()
                            }
                        }
                    }

                    override fun onResults(
                        results: Bundle?
                    ) {
                        if (!isCurrent(session)) return

                        val hypotheses = results
                            ?.getStringArrayList(
                                SpeechRecognizer
                                    .RESULTS_RECOGNITION
                            ).orEmpty()

                        when (
                            val command =
                                JarvisCommands.parse(
                                    hypotheses
                                )
                        ) {
                            JarvisCommands.Command.Open -> {
                                openChatGPT()
                            }

                            JarvisCommands.Command.Exit -> {
                                speakAndStop()
                            }

                            is JarvisCommands.Command.Volume -> {
                                adjustVolume(command)
                                nextRecognition(
                                    950L,
                                    false
                                )
                            }

                            null -> {
                                consecutiveErrors = 0
                                nextRecognition(
                                    850L,
                                    false
                                )
                            }
                        }
                    }

                    override fun onError(
                        error: Int
                    ) {
                        if (!isCurrent(session)) return

                        val normal =
                            error ==
                                SpeechRecognizer.ERROR_NO_MATCH ||
                                error ==
                                SpeechRecognizer.ERROR_SPEECH_TIMEOUT

                        if (
                            mode == MODE_LOCAL &&
                            !normal
                        ) {
                            mode = MODE_COMPATIBLE
                        }

                        if (!normal) {
                            report(
                                "Reconocedor Android: " +
                                    "error $error"
                            )
                        }

                        nextRecognition(
                            if (normal) {
                                800L
                            } else {
                                2400L
                            },
                            !normal
                        )
                    }

                    override fun onEvent(
                        eventType: Int,
                        params: Bundle?
                    ) = Unit
                }
            )

            val request = Intent(
                RecognizerIntent.ACTION_RECOGNIZE_SPEECH
            ).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE,
                    "es-PE"
                )
                putExtra(
                    RecognizerIntent.EXTRA_PARTIAL_RESULTS,
                    true
                )
                putExtra(
                    RecognizerIntent.EXTRA_MAX_RESULTS,
                    5
                )
            }

            engine.startListening(request)

            handler.postDelayed(
                watchdog,
                28000L
            )

        } catch (e: Exception) {
            report(
                "Excepción del reconocedor: " +
                    "${e.message}"
            )

            mode = MODE_COMPATIBLE
            nextRecognition(3000L, true)
        }
    }

    private fun isCurrent(
        session: Int
    ): Boolean {
        return canListen() &&
            session == generation
    }

    private fun adjustVolume(
        command: JarvisCommands.Command.Volume
    ) {
        val max = audio.getStreamMaxVolume(
            AudioManager.STREAM_MUSIC
        )

        val current =
            audio.getStreamVolume(
                AudioManager.STREAM_MUSIC
            )

        val fraction =
            if (max > 0) {
                current * 100.0 / max
            } else {
                0.0
            }

        val target = when (
            command.kind
        ) {
            "up" -> fraction + command.percent
            "down" -> fraction - command.percent
            "set" -> command.percent.toDouble()
            "mute" -> 0.0
            else -> fraction
        }.coerceIn(0.0, 100.0)

        audio.setStreamVolume(
            AudioManager.STREAM_MUSIC,
            (
                target * max / 100.0
            ).roundToInt().coerceIn(0, max),
            0
        )

        report(
            "Volumen multimedia " +
                "${target.roundToInt()}%"
        )
    }

    private fun selectedInput(): AudioDeviceInfo? {
        return try {
            audio.getDevices(
                AudioManager.GET_DEVICES_INPUTS
            ).firstOrNull {
                it.id == inputId
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun startMeter() {
        val source = selectedInput()

        if (source == null) {
            report(
                "Micrófono elegido desconectado. " +
                    "Actualiza lista de micrófonos"
            )
            stopListening("Prueba cancelada")
            return
        }

        try {
            val rate = 16000

            val min = AudioRecord.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )

            if (min <= 0) {
                error("AudioRecord no disponible")
            }

            val rec = AudioRecord.Builder()
                .setAudioSource(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(
                            AudioFormat.ENCODING_PCM_16BIT
                        )
                        .setSampleRate(rate)
                        .setChannelMask(
                            AudioFormat.CHANNEL_IN_MONO
                        )
                        .build()
                )
                .setBufferSizeInBytes(
                    maxOf(min * 2, 6400)
                )
                .build()

            if (
                rec.state !=
                AudioRecord.STATE_INITIALIZED
            ) {
                rec.release()
                error("No inicializó micrófono")
            }

            record = rec

            if (!rec.setPreferredDevice(source)) {
                report(
                    "Android no aceptó " +
                        "preferencia de micrófono"
                )
            }

            rec.startRecording()

            val session = generation

            meterThread = Thread {
                val buffer = ShortArray(800)
                var lastTick = 0L

                while (
                    active &&
                    monitoring &&
                    session == generation &&
                    !Thread.currentThread().isInterrupted
                ) {
                    val n = try {
                        rec.read(
                            buffer,
                            0,
                            buffer.size
                        )
                    } catch (_: Exception) {
                        break
                    }

                    if (n <= 0) break

                    val now =
                        SystemClock.elapsedRealtime()

                    if (
                        now - lastTick <
                        200L
                    ) {
                        continue
                    }

                    lastTick = now

                    val peak = (
                        0 until n
                    ).maxOfOrNull {
                        abs(
                            buffer[it].toInt()
                        )
                    } ?: 0

                    val level = (
                        peak / 327.67
                    ).roundToInt()
                        .coerceIn(0, 100)

                    val route = rec.routedDevice
                        ?.productName
                        ?.toString()
                        ?: "Sin ruta confirmada"

                    reportLevel(
                        level,
                        route
                    )
                }
            }.apply {
                isDaemon = true
                start()
            }

        } catch (e: Exception) {
            report(
                "Prueba de micrófono falló: " +
                    "${e.message}"
            )
            stopListening(
                "Prueba finalizada"
            )
        }
    }

    private fun openChatGPT() {

        if (!active) return

        pausedForChat = true

        endCapture()

        val accessible =
            WashAccessibilityService
                .requestOpenSdAndVoice()

        if (!accessible) {
            ChatOpener.open(this)

            report(
                "Accesibilidad desconectada: " +
                    "ChatGPT abierto sin pulsar Atena"
            )

        } else {
            report(
                "Abriendo Atena; " +
                    "micrófono JARVIS liberado"
            )
        }

        stopForVoice()
    }

    private fun stopForVoice() {
        if (
            !active &&
            recognizer == null &&
            record == null
        ) {
            return
        }

        stopListening(
            "JARVIS entregó micrófono a Atena"
        )
    }

    private fun speakAndStop() {
        if (speakingExit) return

        speakingExit = true
        endCapture()
        active = false

        getSharedPreferences(
            "atena",
            MODE_PRIVATE
        ).edit()
            .putBoolean(
                "wash_should_listen",
                false
            )
            .apply()

        exitTts = TextToSpeech(
            applicationContext
        ) { status ->
            if (
                status ==
                TextToSpeech.SUCCESS
            ) {
                exitTts?.language =
                    Locale("es", "PE")

                exitTts?.speak(
                    "Okey, señor",
                    TextToSpeech.QUEUE_FLUSH,
                    null,
                    "jarvis_exit"
                )
            }
        }

        handler.postDelayed(
            {
                exitTts?.shutdown()
                exitTts = null

                stopForeground(
                    STOP_FOREGROUND_REMOVE
                )
                stopSelf()
            },
            2400L
        )
    }

    private fun stopListening(
        message: String
    ) {
        active = false
        monitoring = false
        pausedForChat = false

        endCapture()

        getSharedPreferences(
            "atena",
            MODE_PRIVATE
        ).edit()
            .putBoolean(
                "wash_should_listen",
                false
            )
            .apply()

        report(message)

        stopForeground(
            STOP_FOREGROUND_REMOVE
        )
        stopSelf()
    }

    override fun onDestroy() {
        active = false
        endCapture()

        exitTts?.shutdown()
        exitTts = null

        if (current.get() === this) {
            current.clear()
        }

        super.onDestroy()
    }

    override fun onBind(
        intent: Intent?
    ): IBinder? = null
}
