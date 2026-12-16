package com.example

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.live.LiveSessionManager
import com.example.live.MayaSpeaker
import com.example.live.MayaWakeWordManager
import com.example.live.ZoyaState
import com.example.tools.ToolExecutionEngine
import com.example.ui.EdgeLightOverlayManager
import com.example.ui.FloatingMayaOverlayManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class ServiceStatus {
    ACTIVE,
    SLEEPING,
    STOPPED
}

class ZoyaForegroundService : Service() {

    private val job = Job()
    private val scope = CoroutineScope(Dispatchers.IO + job)

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null

    lateinit var liveSessionManager: LiveSessionManager
    private lateinit var toolEngine: ToolExecutionEngine
    lateinit var fastIntentEngine: com.example.live.FastIntentEngine
    var wakeWordManager: MayaWakeWordManager? = null

    // WakeLock to prevent the CPU from entering deep sleep and stopping background listening
    private var wakeLock: PowerManager.WakeLock? = null
    private var systemAnnouncementsReceiver: com.example.receivers.SystemAnnouncementsReceiver? = null
    private var autoSleepJob: Job? = null
    private var keepaliveJob: Job? = null
    private var lastNotifiedTitle: String? = null
    private var lastNotifiedText: String? = null

    private var isRecording = false

    private val sampleRate = 16000
    private val channelConfig = AudioFormat.CHANNEL_IN_MONO
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT

    private val outputSampleRate = 24000
    private val outChannelConfig = AudioFormat.CHANNEL_OUT_MONO

    companion object {
        const val NOTIFICATION_ID = 1001
        const val LEGACY_CHANNEL_ID = "MAYA_FOREGROUND_CHANNEL"
        const val CHANNEL_ID = "MAYA_QUIET_FOREGROUND_CHANNEL"
        const val STANDARD_CHANNEL_ID = "MAYA_STANDARD_FOREGROUND_CHANNEL"

        const val ACTION_STOP = "com.example.ACTION_STOP"
        const val ACTION_SLEEP = "com.example.ACTION_SLEEP"
        const val ACTION_WAKE = "com.example.ACTION_WAKE"
        const val ACTION_RELOAD_WAKE_WORD = "com.example.ACTION_RELOAD_WAKE_WORD"

        var currentState: ZoyaState = ZoyaState.IDLE
        var onStateChange: ((ZoyaState) -> Unit)? = null

        var isSleeping: Boolean = false
            private set

        private val _serviceStatus = kotlinx.coroutines.flow.MutableStateFlow(ServiceStatus.ACTIVE)
        val serviceStatus: kotlinx.coroutines.flow.StateFlow<ServiceStatus> = _serviceStatus.asStateFlow()

        private val _messages = kotlinx.coroutines.flow.MutableStateFlow<List<String>>(emptyList())
        val messages: kotlinx.coroutines.flow.StateFlow<List<String>> = _messages.asStateFlow()

        var activeService: ZoyaForegroundService? = null

        fun reloadWakeWordEngine() {
            try {
                activeService?.let { service ->
                    service.createNotificationChannel()
                    service.wakeWordManager?.restartListening()
                    service.refreshNotificationForMode(force = true)
                }
            } catch (_: Exception) {}
        }

        fun isBatteryOptimizationIgnored(context: Context): Boolean {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            return powerManager.isIgnoringBatteryOptimizations(context.packageName)
        }
    }

    override fun onCreate() {
        super.onCreate()
        try {
            activeService = this
            com.example.live.MayaSpeaker.init(this)
            toolEngine = ToolExecutionEngine(this)

            fastIntentEngine = com.example.live.FastIntentEngine(
                context = this,
                toolEngine = toolEngine,
                onStateChange = { state ->
                    currentState = state
                    onStateChange?.invoke(state)
                    FloatingMayaOverlayManager.updateState(state)
                    if (state == ZoyaState.IDLE) {
                        scheduleAutoSleepAfterInactivity()
                    } else {
                        autoSleepJob?.cancel()
                    }
                },
                onMessageLog = { user, maya ->
                    liveSessionManager.addMessage(user)
                    liveSessionManager.addMessage(maya)
                }
            )

            // Acquire Partial WakeLock so background listening doesn't get throttled by Doze
            acquireWakeLock()

            val onAudioOut: (ByteArray) -> Unit = { audioData ->
                playAudio(audioData)
            }

            val onInterruptOut: () -> Unit = {
                try {
                    audioOutputQueue.clear()
                    if (audioTrack?.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        audioTrack?.pause()
                        audioTrack?.flush()
                        audioTrack?.play()
                    }
                } catch (e: Exception) {
                    Log.e("MayaService", "Error flushing track on interrupt", e)
                }
            }

            liveSessionManager = LiveSessionManager(this, toolEngine, onAudioOut, onInterruptOut)

            val standbyMode = com.example.settings.UserSettingsManager.getAssistantStandbyWakeMode(this)
            isSleeping = standbyMode
            _serviceStatus.value = if (standbyMode) ServiceStatus.SLEEPING else ServiceStatus.ACTIVE

            createNotificationChannel()
            val initialText = if (standbyMode) "Standby mode • Say 'Ok Maya' anytime" else "Wake-word standby active"
            val initialNotification = buildNotification(initialText)

            val hasRecordPermission = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hasRecordPermission) {
                try {
                    startForeground(NOTIFICATION_ID, initialNotification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                } catch (e: Exception) {
                    try { startForeground(NOTIFICATION_ID, initialNotification) } catch (_: Exception) {}
                }
            } else {
                try { startForeground(NOTIFICATION_ID, initialNotification) } catch (_: Exception) {}
            }

            // Register system announcements for real-time flight mode & battery charging alerts
            try {
                val receiver = com.example.receivers.SystemAnnouncementsReceiver()
                val filter = com.example.receivers.SystemAnnouncementsReceiver.createIntentFilter()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    registerReceiver(receiver, filter)
                }
                systemAnnouncementsReceiver = receiver
            } catch (e: Exception) {
                Log.e("MayaService", "Error registering SystemAnnouncementsReceiver", e)
            }

            // Initialize EdgeLightOverlayManager with user preferences
            EdgeLightOverlayManager.init(applicationContext)
            if (!isSleeping && EdgeLightOverlayManager.isOverlayPermitted(applicationContext)) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    EdgeLightOverlayManager.updateState(ZoyaState.IDLE, applicationContext)
                }
            } else {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    EdgeLightOverlayManager.hide()
                }
            }

            // Show floating Maya Assistant Bubble on screen edge
            if (FloatingMayaOverlayManager.isOverlayPermitted(applicationContext)) {
                FloatingMayaOverlayManager.show(applicationContext)
            }

            scope.launch {
                liveSessionManager.zoyaState.collect { state ->
                    currentState = state
                    onStateChange?.invoke(state)
                    FloatingMayaOverlayManager.updateState(state)

                    if (!isSleeping) {
                        if (EdgeLightOverlayManager.getMode() != EdgeLightOverlayManager.EdgeLightMode.OFF &&
                            EdgeLightOverlayManager.isOverlayPermitted(applicationContext)
                        ) {
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                EdgeLightOverlayManager.updateState(state, applicationContext)
                            }
                        } else {
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                EdgeLightOverlayManager.hide()
                            }
                        }
                    }

                    if (state == ZoyaState.SPEAKING) {
                        autoSleepJob?.cancel()
                        wakeWordManager?.pauseListening()
                    } else if (state == ZoyaState.IDLE) {
                        if (!isSleeping && !isRecording) {
                            wakeWordManager?.resumeListening()
                            scheduleAutoSleepAfterInactivity()
                        }
                    } else {
                        autoSleepJob?.cancel()
                    }
                }
            }

            scope.launch {
                liveSessionManager.messages.collect { msgList ->
                    _messages.value = msgList
                }
            }

            initAudioTrack()

            // Setup Wake Word Manager for "Ok Maya" (Quietly listens in Standby without waking until called!)
            initWakeWordManager()
            startWakeWordKeepaliveLoop()

            // Only open live WebSocket immediately when NOT in Google-Assistant Standby mode
            if (!standbyMode) {
                liveSessionManager.startSession()
            }
        } catch (e: Exception) {
            Log.e("MayaService", "Error in onCreate", e)
        }
    }

    private fun acquireWakeLock() {
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "Maya::BackgroundListeningWakeLock"
            ).apply {
                setReferenceCounted(false)
                acquire(24 * 60 * 60 * 1000L) // 24 hours lock
            }
            Log.d("MayaService", "Acquired partial WakeLock for background service.")
        } catch (e: Exception) {
            Log.e("MayaService", "Failed to acquire WakeLock: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
                Log.d("MayaService", "Released WakeLock.")
            }
        } catch (e: Exception) {
            Log.e("MayaService", "Error releasing WakeLock: ${e.message}")
        }
    }

    private fun startWakeWordKeepaliveLoop() {
        keepaliveJob?.cancel()
        keepaliveJob = scope.launch {
            while (isActive) {
                kotlinx.coroutines.delay(20_000L)
                try {
                    if (wakeLock?.isHeld != true) {
                        acquireWakeLock()
                    }
                    if (!isRecording &&
                        currentState != ZoyaState.SPEAKING &&
                        com.example.settings.UserSettingsManager.getWakeWordEnabled(this@ZoyaForegroundService)
                    ) {
                        wakeWordManager?.ensureAlive()
                    }
                } catch (e: Exception) {
                    Log.w("MayaService", "Keepalive check warning: ${e.message}")
                }
            }
        }
    }

    private fun initWakeWordManager() {
        wakeWordManager = MayaWakeWordManager(this) { heardPhrase ->
            Log.i("MayaService", "Wake word recognized: '$heardPhrase'. Waking up Maya!")
            autoSleepJob?.cancel()
            triggerHapticFeedback()

            val cleanCommand = heardPhrase
                .replace(Regex("(?i)^(ok|okay|hey|hello|hi|ओए|सुनो|ओके|हे)?\\s*(maya|माया|zoya|जोया|joya|माय|माई|मैया)[,\\s]*"), "")
                .trim()

            if (isSleeping) {
                wakeUp(speakGreeting = false, connectSocket = false)
            }

            if (cleanCommand.isNotEmpty() && !cleanCommand.equals(heardPhrase, ignoreCase = true)) {
                handleUserCommand(cleanCommand)
            } else if (heardPhrase.contains("google", ignoreCase = true) || heardPhrase.contains("गूगल")) {
                handleUserCommand(heardPhrase)
            } else {
                // Instant sweet response locally without server lag!
                val userName = com.example.settings.UserSettingsManager.getUserName(this)
                val sweetReply = "हाँ $userName, बोलो!"
                liveSessionManager.addMessage("You: Ok Maya")
                liveSessionManager.addMessage("Maya: $sweetReply")
                currentState = ZoyaState.SPEAKING
                onStateChange?.invoke(ZoyaState.SPEAKING)
                FloatingMayaOverlayManager.updateState(ZoyaState.SPEAKING)
                com.example.live.MayaSpeaker.speak(sweetReply, flush = true) {
                    currentState = ZoyaState.LISTENING
                    onStateChange?.invoke(ZoyaState.LISTENING)
                    FloatingMayaOverlayManager.updateState(ZoyaState.LISTENING)
                    wakeWordManager?.startCommandRecognition { userCommand ->
                        handleUserCommand(userCommand)
                    }
                }
            }
        }

        if (com.example.settings.UserSettingsManager.getWakeWordEnabled(this)) {
            wakeWordManager?.startListening()
        }
    }

    fun handleUserCommand(command: String) {
        autoSleepJob?.cancel()
        if (command.isBlank()) {
            currentState = ZoyaState.IDLE
            onStateChange?.invoke(ZoyaState.IDLE)
            wakeWordManager?.resumeListening()
            scheduleAutoSleepAfterInactivity()
            return
        }

        val clean = command
            .replace(Regex("(?i)^(ok|okay|hey|hello|hi|ओए|सुनो|ओके|हे)?\\s*(maya|माया|zoya|जोया|joya|माय|माई|मैया)[,\\s]*"), "")
            .trim()
        val textToProcess = if (clean.isNotEmpty()) clean else command

        currentState = ZoyaState.THINKING
        onStateChange?.invoke(ZoyaState.THINKING)

        val handled = fastIntentEngine.processFastIntent(textToProcess) ||
                      fastIntentEngine.processFastIntent(command)
        if (handled) {
            Log.i("MayaService", "Command '$textToProcess' handled instantly by FastIntentEngine!")
            return
        }

        // Forward to Gemini Live Session (handles auto-connect, chat logging, and response watchdog)
        liveSessionManager.sendTextMessage(textToProcess)
    }

    private fun scheduleAutoSleepAfterInactivity(delayMs: Long = 8000L) {
        if (!com.example.settings.UserSettingsManager.getAssistantStandbyWakeMode(this)) return
        if (isSleeping) return
        autoSleepJob?.cancel()
        autoSleepJob = scope.launch {
            kotlinx.coroutines.delay(delayMs)
            if (currentState == ZoyaState.IDLE && !isSleeping) {
                Log.i("MayaService", "Returning to quiet Google Assistant standby sleep after inactivity.")
                putToSleep(silent = true)
            }
        }
    }

    private fun triggerHapticFeedback() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vibratorManager = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vibratorManager.defaultVibrator.vibrate(VibrationEffect.createOneShot(100, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createOneShot(100, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    vibrator.vibrate(100)
                }
            }
        } catch (_: Exception) {}
    }

    private val audioOutputQueue = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
    private var isAudioPlaybackActive = false

    private fun startAudioPlaybackLoop() {
        isAudioPlaybackActive = true
        scope.launch(Dispatchers.IO) {
            while (isActive && isAudioPlaybackActive) {
                try {
                    val data = audioOutputQueue.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (data != null) {
                        if (audioTrack?.playState != AudioTrack.PLAYSTATE_PLAYING) {
                            audioTrack?.play()
                        }
                        audioTrack?.write(data, 0, data.size)
                    }
                } catch (e: Exception) {
                    Log.e("MayaService", "Playback loop error", e)
                }
            }
        }
    }

    private fun initAudioTrack() {
        try {
            val minBuf = AudioTrack.getMinBufferSize(outputSampleRate, outChannelConfig, audioFormat)
            val finalBuf = if (minBuf > 0) minBuf * 4 else 8192

            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(audioFormat)
                        .setSampleRate(outputSampleRate)
                        .setChannelMask(outChannelConfig)
                        .build()
                )
                .setBufferSizeInBytes(finalBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            audioTrack?.play()
            startAudioPlaybackLoop()
        } catch (e: Exception) {
            Log.e("MayaService", "Error initializing AudioTrack", e)
        }
    }

    private fun playAudio(data: ByteArray) {
        try {
            audioOutputQueue.offer(data)
        } catch (e: Exception) {
            Log.e("MayaService", "Error queueing audio", e)
        }
    }

    private fun startMicrophoneLoop() {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            Log.e("MayaService", "Missing RECORD_AUDIO permission")
            return
        }

        try {
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
            val finalBuf = if (minBuf > 0) minBuf * 4 else 8192

            val ctx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                createAttributionContext("maya_audio")
            } else {
                this
            }

            audioRecord = AudioRecord.Builder()
                .setContext(ctx)
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelConfig)
                        .setEncoding(audioFormat)
                        .build()
                )
                .setBufferSizeInBytes(finalBuf)
                .build()

            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                Log.e("MayaService", "AudioRecord initialization failed!")
                return
            }

            audioRecord?.startRecording()
            isRecording = true

            scope.launch(Dispatchers.IO) {
                val chunkSize = 1600
                val audioBuffer = ShortArray(chunkSize)
                while (isActive && isRecording) {
                    try {
                        val readResult = audioRecord?.read(audioBuffer, 0, chunkSize) ?: 0
                        if (readResult > 0) {
                            processAudio(audioBuffer, readResult)
                        }
                    } catch (e: Exception) {
                        Log.e("MayaService", "Error reading audio", e)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("MayaService", "Error starting microphone", e)
        }
    }

    private fun processAudio(buffer: ShortArray, length: Int) {
        val state = liveSessionManager.zoyaState.value
        if (state != ZoyaState.IDLE) {
            liveSessionManager.sendAudioData(buffer, length)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "STOP", ACTION_STOP -> {
                Log.i("MayaService", "Received STOP action. Stopping Maya completely.")
                stopMayaCompletely()
                return START_NOT_STICKY
            }
            ACTION_SLEEP -> {
                Log.i("MayaService", "Received SLEEP action. Putting Maya to sleep.")
                putToSleep()
                return START_STICKY
            }
            ACTION_WAKE -> {
                Log.i("MayaService", "Received WAKE action. Waking Maya up.")
                wakeUp()
                return START_STICKY
            }
            ACTION_RELOAD_WAKE_WORD -> {
                wakeWordManager?.restartListening()
                refreshNotificationForMode()
                return START_STICKY
            }
        }
        if (!isRecording && currentState != ZoyaState.SPEAKING) {
            wakeWordManager?.ensureAlive()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    fun sendTextMessage(text: String) {
        autoSleepJob?.cancel()
        if (isSleeping) {
            wakeUp(speakGreeting = false, connectSocket = false)
        }
        val handled = fastIntentEngine.processFastIntent(text)
        if (handled) {
            Log.i("MayaService", "Command '$text' executed INSTANTLY locally via sendTextMessage!")
            return
        }
        liveSessionManager.sendTextMessage(text)
    }

    fun reconnectSession() {
        autoSleepJob?.cancel()
        if (isSleeping) {
            wakeUp(speakGreeting = true, connectSocket = true)
        } else {
            liveSessionManager.startSession()
        }
    }

    fun putToSleep(silent: Boolean = false) {
        autoSleepJob?.cancel()
        if (isSleeping) return
        isSleeping = true
        _serviceStatus.value = ServiceStatus.SLEEPING
        try {
            // Disconnect heavy audio socket to save data & battery
            liveSessionManager.stopSession()
            // Stop continuous Gemini mic loop
            isRecording = false
            try { audioRecord?.stop() } catch (_: Exception) {}
            // Hide edge lights & set HUD idle
            currentState = ZoyaState.IDLE
            onStateChange?.invoke(ZoyaState.IDLE)
            FloatingMayaOverlayManager.updateState(ZoyaState.IDLE)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                EdgeLightOverlayManager.hide()
            }

            // In Google Assistant Standby mode, keep low-power wake detector ready for "Ok Maya"
            val handsfree = com.example.settings.UserSettingsManager.getWakeWordEnabled(this)
            val standby = com.example.settings.UserSettingsManager.getAssistantStandbyWakeMode(this)
            if (handsfree && standby) {
                wakeWordManager?.resumeListening()
            } else {
                wakeWordManager?.pauseListening()
            }

            if (!silent) {
                triggerHapticFeedback()
            }
            refreshNotificationForMode()
            Log.i("MayaService", "Maya entered standby sleep mode.")
        } catch (e: Exception) {
            Log.e("MayaService", "Error putting Maya to sleep", e)
        }
    }

    fun wakeUp(speakGreeting: Boolean = true, connectSocket: Boolean = false) {
        autoSleepJob?.cancel()
        if (!isSleeping && _serviceStatus.value == ServiceStatus.ACTIVE) return
        isSleeping = false
        _serviceStatus.value = ServiceStatus.ACTIVE
        try {
            triggerHapticFeedback()
            initAudioTrack()
            if (connectSocket) {
                // Prevent mic conflict between Porcupine and LiveSession AudioRecord
                wakeWordManager?.pauseListening()
                startMicrophoneLoop()
                liveSessionManager.startSession(silentReconnect = !speakGreeting)
            } else {
                wakeWordManager?.resumeListening()
            }
            FloatingMayaOverlayManager.updateState(ZoyaState.LISTENING)
            refreshNotificationForMode()
            if (speakGreeting) {
                val userName = com.example.settings.UserSettingsManager.getUserName(this)
                com.example.live.MayaSpeaker.speak("हाँ $userName, बोलो!") {
                    scheduleAutoSleepAfterInactivity()
                }
            }
            Log.i("MayaService", "Maya has AWOKEN from standby!")
        } catch (e: Exception) {
            Log.e("MayaService", "Error waking up Maya", e)
        }
    }

    fun triggerVoiceCommand() {
        autoSleepJob?.cancel()
        if (isSleeping) {
            wakeUp(speakGreeting = false, connectSocket = false)
        }
        wakeWordManager?.releaseMic()
        currentState = ZoyaState.LISTENING
        onStateChange?.invoke(ZoyaState.LISTENING)
        FloatingMayaOverlayManager.updateState(ZoyaState.LISTENING)
        triggerHapticFeedback()
        wakeWordManager?.startCommandRecognition { userCommand ->
            handleUserCommand(userCommand)
        }
    }

    fun stopMayaCompletely() {
        try {
            val prefs = getSharedPreferences("ZoyaPrefs", Context.MODE_PRIVATE)
            prefs.edit().putBoolean("maya_explicitly_stopped", true).apply()
            _serviceStatus.value = ServiceStatus.STOPPED
            releaseWakeLock()
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                EdgeLightOverlayManager.hide()
                FloatingMayaOverlayManager.hide()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            stopSelf()
            Log.i("MayaService", "Maya stopped completely by user.")
        } catch (e: Exception) {
            Log.e("MayaService", "Error stopping service completely: ${e.message}")
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val prefs = getSharedPreferences("ZoyaPrefs", Context.MODE_PRIVATE)
        val explicitlyStopped = prefs.getBoolean("maya_explicitly_stopped", false)
        if (explicitlyStopped) {
            Log.i("MayaService", "Maya was explicitly stopped. Will not restart onTaskRemoved.")
            return
        }

        Log.i("MayaService", "App task swiped away from recent apps. Keeping Maya alive in background!")

        // Schedule immediate restart alarm only if not explicitly stopped
        try {
            val restartServiceIntent = Intent(applicationContext, ZoyaForegroundService::class.java).apply {
                setPackage(packageName)
            }
            val restartPendingIntent = PendingIntent.getService(
                applicationContext,
                101,
                restartServiceIntent,
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
            )
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarmManager.set(
                AlarmManager.RTC,
                System.currentTimeMillis() + 1000,
                restartPendingIntent
            )
        } catch (e: Exception) {
            Log.e("MayaService", "Error scheduling restart alarm onTaskRemoved", e)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        activeService = null
        isRecording = false
        isAudioPlaybackActive = false
        currentState = ZoyaState.IDLE
        onStateChange?.invoke(currentState)
        audioOutputQueue.clear()

        releaseWakeLock()

        keepaliveJob?.cancel()
        autoSleepJob?.cancel()
        try { wakeWordManager?.destroy() } catch (_: Exception) {}
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        try { audioTrack?.stop() } catch (_: Exception) {}
        try { audioTrack?.release() } catch (_: Exception) {}
        try { liveSessionManager.stopSession() } catch (_: Exception) {}
        try { EdgeLightOverlayManager.hide() } catch (_: Exception) {}
        try { FloatingMayaOverlayManager.hide() } catch (_: Exception) {}
        try {
            systemAnnouncementsReceiver?.let { unregisterReceiver(it) }
            systemAnnouncementsReceiver = null
        } catch (_: Exception) {}
        job.cancel()
    }

    private fun activeChannelId(): String {
        val quietEnabled = com.example.settings.UserSettingsManager.getQuietServiceNotification(this)
        return if (quietEnabled) CHANNEL_ID else STANDARD_CHANNEL_ID
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            try {
                // Remove legacy noisy channel if present from older builds
                manager?.deleteNotificationChannel(LEGACY_CHANNEL_ID)
            } catch (_: Exception) {}

            val quietChannel = NotificationChannel(
                CHANNEL_ID,
                "Maya Background Service (Silent)",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Silent background channel keeping Porcupine wake-word detection ready"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            manager?.createNotificationChannel(quietChannel)

            if (!com.example.settings.UserSettingsManager.getQuietServiceNotification(this)) {
                val standardChannel = NotificationChannel(
                    STANDARD_CHANNEL_ID,
                    "Maya Background Service",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Background status for Maya wake-word service"
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                manager?.createNotificationChannel(standardChannel)
            }
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Action: Stop service completely
        val stopIntent = Intent(this, ZoyaForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Action: Sleep
        val sleepIntent = Intent(this, ZoyaForegroundService::class.java).apply {
            action = ACTION_SLEEP
        }
        val sleepPendingIntent = PendingIntent.getService(
            this,
            2,
            sleepIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Action: Wake
        val wakeIntent = Intent(this, ZoyaForegroundService::class.java).apply {
            action = ACTION_WAKE
        }
        val wakePendingIntent = PendingIntent.getService(
            this,
            3,
            wakeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val quietEnabled = com.example.settings.UserSettingsManager.getQuietServiceNotification(this)
        val title = if (isSleeping) "Maya Standby" else "Maya Wake Service"
        lastNotifiedTitle = title
        lastNotifiedText = statusText

        val builder = NotificationCompat.Builder(this, activeChannelId())
            .setContentTitle(title)
            .setContentText(statusText)
            .setSmallIcon(R.mipmap.ic_launcher_round)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(if (quietEnabled) NotificationCompat.VISIBILITY_SECRET else NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(
                if (quietEnabled) NotificationCompat.FOREGROUND_SERVICE_DEFERRED
                else NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE
            )
            .setPriority(if (quietEnabled) NotificationCompat.PRIORITY_MIN else NotificationCompat.PRIORITY_LOW)

        if (isSleeping) {
            builder.addAction(android.R.drawable.ic_lock_power_off, "⚡ जगाएं", wakePendingIntent)
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "🛑 बंद करें", stopPendingIntent)
        } else {
            builder.addAction(android.R.drawable.ic_media_pause, "😴 सुलाएं", sleepPendingIntent)
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "🛑 बंद करें", stopPendingIntent)
        }

        return builder.build()
    }

    private fun refreshNotificationForMode(force: Boolean = false) {
        val text = if (isSleeping) {
            "Standby mode • Say 'Ok Maya' anytime"
        } else {
            "Wake-word standby active"
        }
        updateNotification(text, force = force)
    }

    private fun updateNotification(statusText: String, force: Boolean = false) {
        val title = if (isSleeping) "Maya Standby" else "Maya Wake Service"
        if (!force && title == lastNotifiedTitle && statusText == lastNotifiedText) {
            return
        }
        val notification = buildNotification(statusText)
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, notification)
    }
}
