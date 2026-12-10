package com.troly.liquid3d

import android.Manifest
import android.app.*
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.text.Normalizer

class AssistantForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "troly_247_channel"
        const val NOTIF_ID = 3001
        const val KEY_HOTWORD_ENABLED = "hotword_enabled"
        const val ACTION_UPDATE_CONFIG = "com.troly.liquid3d.UPDATE_HOTWORD"
        const val ACTION_START_HOTWORD = "com.troly.liquid3d.START_HOTWORD"
        const val ACTION_STOP_HOTWORD = "com.troly.liquid3d.STOP_HOTWORD"
        const val ACTION_PAUSE_FOR_SPEECH = "com.troly.liquid3d.PAUSE_FOR_SPEECH"
        const val ACTION_RESUME_AFTER_SPEECH = "com.troly.liquid3d.RESUME_AFTER_SPEECH"
        const val ACTION_ENABLE_FROM_TILE = "com.troly.liquid3d.ENABLE_FROM_TILE"
        const val ACTION_DISABLE_FROM_TILE = "com.troly.liquid3d.DISABLE_FROM_TILE"

        var eventCallback: ((String, Map<String, Any?>) -> Unit)? = null
        var isRunning = false
        var isHotwordActive = false

        @Volatile
        private var activeInstance: AssistantForegroundService? = null

        fun isHotwordEnabledPref(context: Context): Boolean {
            val prefs = context.getSharedPreferences(NativeTtsEngine.PREFS_NAME, Context.MODE_PRIVATE)
            return if (prefs.contains(KEY_HOTWORD_ENABLED)) {
                prefs.getBoolean(KEY_HOTWORD_ENABLED, false)
            } else {
                prefs.getBoolean(AssistantQuickSettingsTileService.KEY_ASSISTANT_TILE_ENABLED, false)
            }
        }

        fun setHotwordEnabledPref(context: Context, enabled: Boolean, syncTile: Boolean = true) {
            val prefs = context.getSharedPreferences(NativeTtsEngine.PREFS_NAME, Context.MODE_PRIVATE)
            val editor = prefs.edit().putBoolean(KEY_HOTWORD_ENABLED, enabled)
            if (syncTile) {
                editor.putBoolean(AssistantQuickSettingsTileService.KEY_ASSISTANT_TILE_ENABLED, enabled)
            }
            editor.apply()
            if (syncTile) {
                AssistantQuickSettingsTileService.refreshTile(context)
            }
        }

        fun pauseHotwordForTtsImmediate() {
            val svc = activeInstance ?: return
            svc.pausedForTtsSpeech = true
            svc.stopRecognizerNow()
        }

        fun pauseHotwordForCommandImmediate() {
            val svc = activeInstance ?: return
            svc.pausedForForegroundSpeech = true
            svc.stopRecognizerNow()
        }

        fun resumeHotwordAfterTts(context: Context) {
            val svc = activeInstance ?: return
            svc.pausedForTtsSpeech = false
            svc.loadHotwordPrefs()
            if (svc.hotwordDesired &&
                !svc.pausedForForegroundSpeech &&
                svc.hasMicPermission() &&
                AudioCoordinator.canHotwordServiceRecognize(context)
            ) {
                svc.errorBackoffIndex = 0
                svc.scheduleRecognizerStart(160L)
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var hotwordPhrase = "ok trợ lý"
    private var lockscreenEnabled = true
    private var hotwordDesired = false
    @Volatile
    private var pausedForForegroundSpeech = false
    @Volatile
    private var pausedForTtsSpeech = false
    private var restartRunnable: Runnable? = null
    private var lastHotwordTriggerAt = 0L
    private val backoffStepsMs = longArrayOf(600L, 1500L, 3000L)
    private var errorBackoffIndex = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        isRunning = true
        createChannel()
        loadHotwordPrefs()
        startForegroundSafely(buildStickyNotification("Trợ lý đang nghe OK trợ lý"))
        acquirePartialWakeLock()
        AudioCoordinator.init(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_UPDATE_CONFIG -> {
                loadHotwordPrefs()
                if (hotwordDesired && hasMicPermission() && !pausedForForegroundSpeech && !pausedForTtsSpeech) {
                    errorBackoffIndex = 0
                    updateNotification("Trợ lý đang nghe OK trợ lý")
                    scheduleRecognizerStart(180L)
                }
            }
            ACTION_START_HOTWORD, ACTION_ENABLE_FROM_TILE -> {
                val fromTile = intent.action == ACTION_ENABLE_FROM_TILE
                loadHotwordPrefs()
                if (!hasMicPermission()) {
                    hotwordDesired = false
                    isHotwordActive = false
                    setHotwordEnabledPref(this, false, syncTile = true)
                    AudioCoordinator.onHotwordServiceDisabled(this)
                    updateNotification("Chưa có quyền Mic - Bấm để cấp quyền")
                    eventCallback?.invoke("mic_permission_required", mapOf("reason" to "hotword"))
                } else {
                    hotwordDesired = true
                    pausedForForegroundSpeech = false
                    pausedForTtsSpeech = false
                    errorBackoffIndex = 0
                    setHotwordEnabledPref(this, true, syncTile = !fromTile)
                    AudioCoordinator.onHotwordServiceEnabled(this)
                    updateNotification("Trợ lý đang nghe OK trợ lý")
                    if (AudioCoordinator.canHotwordServiceRecognize(this)) {
                        scheduleRecognizerStart(150L)
                    }
                }
            }
            ACTION_STOP_HOTWORD, ACTION_DISABLE_FROM_TILE -> {
                val fromTile = intent.action == ACTION_DISABLE_FROM_TILE
                hotwordDesired = false
                isHotwordActive = false
                pausedForForegroundSpeech = false
                pausedForTtsSpeech = false
                errorBackoffIndex = 0
                setHotwordEnabledPref(this, false, syncTile = !fromTile)
                AudioCoordinator.onHotwordServiceDisabled(this)
                stopRecognizerNow()
                setOverlayListening(false)
                updateNotification("Trợ Lý đang tạm tắt Mic")
            }
            ACTION_PAUSE_FOR_SPEECH -> {
                pausedForForegroundSpeech = true
                stopRecognizerNow()
            }
            ACTION_RESUME_AFTER_SPEECH -> {
                pausedForForegroundSpeech = false
                loadHotwordPrefs()
                if (hotwordDesired && hasMicPermission() && !pausedForTtsSpeech && AudioCoordinator.canHotwordServiceRecognize(this)) {
                    errorBackoffIndex = 0
                    scheduleRecognizerStart(320L)
                }
            }
            else -> {
                loadHotwordPrefs()
                if (hotwordDesired && hasMicPermission() && !pausedForForegroundSpeech && !pausedForTtsSpeech && AudioCoordinator.canHotwordServiceRecognize(this)) {
                    errorBackoffIndex = 0
                    updateNotification("Trợ lý đang nghe OK trợ lý")
                    scheduleRecognizerStart(250L)
                }
            }
        }
        return START_STICKY
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun loadHotwordPrefs() {
        val prefs = getSharedPreferences(NativeTtsEngine.PREFS_NAME, Context.MODE_PRIVATE)
        hotwordPhrase = (prefs.getString("hotword_phrase", "OK trợ lý") ?: "OK trợ lý")
            .lowercase()
            .trim()
        lockscreenEnabled = prefs.getBoolean("lockscreen_assistant", true)
        val hasSeparateFlag = prefs.contains(KEY_HOTWORD_ENABLED)
        val tileEnabled = prefs.getBoolean(AssistantQuickSettingsTileService.KEY_ASSISTANT_TILE_ENABLED, false)
        hotwordDesired = if (hasSeparateFlag) {
            prefs.getBoolean(KEY_HOTWORD_ENABLED, false)
        } else {
            tileEnabled
        }
        if (hasSeparateFlag && tileEnabled != hotwordDesired) {
            prefs.edit().putBoolean(AssistantQuickSettingsTileService.KEY_ASSISTANT_TILE_ENABLED, hotwordDesired).apply()
            AssistantQuickSettingsTileService.refreshTile(this)
        }
    }

    private fun normalizeDiacritics(input: String): String {
        val normalized = Normalizer.normalize(input.lowercase().trim(), Normalizer.Form.NFD)
        return normalized.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace("đ", "d")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun isHotwordMatch(spoken: String): Boolean {
        val lower = spoken.lowercase().trim()
        val plain = normalizeDiacritics(spoken)
        val cleanTarget = normalizeDiacritics(hotwordPhrase.ifBlank { "ok trợ lý" })
        return lower.contains("ok trợ lý") ||
            lower.contains("ok trợ lí") ||
            lower.contains("hey vĩ lương") ||
            plain.contains("ok tro ly") ||
            plain.contains("oke tro ly") ||
            plain.contains("o ke tro ly") ||
            plain.contains("ok tro li") ||
            plain.contains("hey vi luong") ||
            plain.contains("hey vy luong") ||
            (cleanTarget.isNotBlank() && plain.contains(cleanTarget))
    }

    private fun resolveSpeechComponent(): ComponentName? {
        return try {
            val query = Intent(RecognitionService.SERVICE_INTERFACE)
            val services = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentServices(query, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentServices(query, 0)
            }
            if (services.isEmpty()) return null
            val preferred = services.firstOrNull {
                val pkg = it.serviceInfo.packageName.lowercase()
                pkg.contains("google") || pkg.contains("tts") || pkg.contains("honor") || pkg.contains("huawei")
            } ?: services.first()
            ComponentName(preferred.serviceInfo.packageName, preferred.serviceInfo.name)
        } catch (_: Exception) {
            null
        }
    }

    private fun scheduleRecognizerStart(delayMs: Long) {
        restartRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            restartRunnable = null
            startHotwordRecognitionNow()
        }
        restartRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun stopRecognizerNow() {
        restartRunnable?.let { mainHandler.removeCallbacks(it) }
        restartRunnable = null
        val cleanup = Runnable {
            try {
                speechRecognizer?.cancel()
                speechRecognizer?.destroy()
            } catch (_: Exception) {
            }
            speechRecognizer = null
            isHotwordActive = false
            AudioCoordinator.registerHotwordRecognizerActive(false)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            cleanup.run()
        } else {
            mainHandler.post(cleanup)
        }
    }

    private fun startHotwordRecognitionNow() {
        mainHandler.post {
            if (!hotwordDesired ||
                pausedForForegroundSpeech ||
                pausedForTtsSpeech ||
                !hasMicPermission() ||
                !AudioCoordinator.canHotwordServiceRecognize(this)
            ) {
                isHotwordActive = false
                AudioCoordinator.registerHotwordRecognizerActive(false)
                return@post
            }

            try {
                speechRecognizer?.cancel()
                speechRecognizer?.destroy()
            } catch (_: Exception) {
            }
            speechRecognizer = null

            val recognizer = try {
                if (SpeechRecognizer.isRecognitionAvailable(this)) {
                    SpeechRecognizer.createSpeechRecognizer(this)
                } else {
                    val comp = resolveSpeechComponent()
                    if (comp != null) SpeechRecognizer.createSpeechRecognizer(this, comp) else null
                }
            } catch (_: Exception) {
                val comp = resolveSpeechComponent()
                if (comp != null) SpeechRecognizer.createSpeechRecognizer(this, comp) else null
            }

            if (recognizer == null) {
                isHotwordActive = false
                AudioCoordinator.registerHotwordRecognizerActive(false)
                eventCallback?.invoke("hotword_status", mapOf("active" to false, "reason" to "no_recognizer"))
                return@post
            }

            speechRecognizer = recognizer
            AudioCoordinator.registerHotwordRecognizerActive(true)
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    isHotwordActive = true
                    errorBackoffIndex = 0
                    AudioCoordinator.registerHotwordRecognizerActive(true)
                    eventCallback?.invoke("hotword_status", mapOf("active" to true))
                }

                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {
                    if (!pausedForForegroundSpeech && !pausedForTtsSpeech) {
                        eventCallback?.invoke("hotword_rms", mapOf("rms" to rmsdB))
                    }
                }
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    isHotwordActive = false
                    AudioCoordinator.registerHotwordRecognizerActive(false)
                }

                override fun onError(error: Int) {
                    isHotwordActive = false
                    AudioCoordinator.registerHotwordRecognizerActive(false)
                    if (!hotwordDesired || pausedForForegroundSpeech || pausedForTtsSpeech) return
                    if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                        hotwordDesired = false
                        setHotwordEnabledPref(this@AssistantForegroundService, false, syncTile = true)
                        AudioCoordinator.onHotwordServiceDisabled(this@AssistantForegroundService)
                        eventCallback?.invoke("mic_permission_required", mapOf("reason" to "insufficient_permissions"))
                        return
                    }
                    if (!AudioCoordinator.canHotwordServiceRecognize(this@AssistantForegroundService)) return
                    val delay = backoffStepsMs[errorBackoffIndex.coerceIn(0, backoffStepsMs.lastIndex)]
                    errorBackoffIndex = (errorBackoffIndex + 1).coerceAtMost(backoffStepsMs.lastIndex)
                    eventCallback?.invoke(
                        "hotword_status",
                        mapOf("active" to false, "error" to error, "retryDelayMs" to delay)
                    )
                    scheduleRecognizerStart(delay)
                }

                override fun onResults(results: Bundle?) {
                    isHotwordActive = false
                    AudioCoordinator.registerHotwordRecognizerActive(false)
                    errorBackoffIndex = 0
                    val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val heard = list?.firstOrNull()?.trim() ?: ""
                    if (heard.isNotEmpty() && isHotwordMatch(heard)) {
                        triggerWakeFromHotword(heard)
                        return
                    }
                    if (hotwordDesired &&
                        !pausedForForegroundSpeech &&
                        !pausedForTtsSpeech &&
                        AudioCoordinator.canHotwordServiceRecognize(this@AssistantForegroundService)
                    ) {
                        scheduleRecognizerStart(backoffStepsMs[0])
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val heard = list?.firstOrNull()?.trim() ?: ""
                    if (heard.isNotEmpty()) {
                        errorBackoffIndex = 0
                        if (isHotwordMatch(heard)) {
                            triggerWakeFromHotword(heard)
                        }
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "vi-VN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            }
            try {
                recognizer.startListening(intent)
            } catch (_: Exception) {
                isHotwordActive = false
                AudioCoordinator.registerHotwordRecognizerActive(false)
                if (hotwordDesired &&
                    !pausedForForegroundSpeech &&
                    !pausedForTtsSpeech &&
                    AudioCoordinator.canHotwordServiceRecognize(this)
                ) {
                    val delay = backoffStepsMs[errorBackoffIndex.coerceIn(0, backoffStepsMs.lastIndex)]
                    errorBackoffIndex = (errorBackoffIndex + 1).coerceAtMost(backoffStepsMs.lastIndex)
                    scheduleRecognizerStart(delay)
                }
            }
        }
    }

    private fun vibrateLight() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(VibrationEffect.createOneShot(70L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(VibrationEffect.createOneShot(70L, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    v.vibrate(70L)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun startOverlayServiceSafely(overlayIntent: Intent): Boolean {
        if (!Settings.canDrawOverlays(this)) {
            updateNotification("Chưa có quyền Overlay — Bấm Cài đặt để bật bong bóng nổi")
            eventCallback?.invoke("overlay_permission_required", mapOf("reason" to "hotword_overlay"))
            return false
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(overlayIntent)
            } else {
                startService(overlayIntent)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun triggerWakeFromHotword(matchedPhrase: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastHotwordTriggerAt < 2500L) return
        lastHotwordTriggerAt = now

        pausedForForegroundSpeech = true
        AudioCoordinator.acquireForegroundCommandMic(this)
        stopRecognizerNow()
        vibrateLight()

        val bubbleIntent = Intent(this, FloatingBubbleService::class.java).apply {
            action = FloatingBubbleService.ACTION_SHOW
            putExtra("listening", true)
        }
        startOverlayServiceSafely(bubbleIntent)

        val islandIntent = Intent(this, FloatingBubbleService::class.java).apply {
            action = FloatingBubbleService.ACTION_SHOW_MUSIC_ISLAND
            putExtra("title", "Dạ em nghe • Nói lệnh trong 10s")
            putExtra("playing", true)
        }
        startOverlayServiceSafely(islandIntent)
        setOverlayListening(true)

        if (lockscreenEnabled) {
            wakeScreenAndShowApp()
        } else {
            val tabIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra("open_tab", 3)
                putExtra("hotword_triggered", true)
                putExtra("start_listening", true)
            }
            try {
                startActivity(tabIntent)
            } catch (_: Exception) {
            }
        }

        eventCallback?.invoke("hotword_detected", mapOf("phrase" to matchedPhrase))
    }

    private fun acquirePartialWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TroLyLiquid3D::HotwordWakeLock")
            wakeLock?.acquire(24 * 60 * 60 * 1000L)
        } catch (_: Exception) {
        }
    }

    private fun wakeScreenAndShowApp() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val partial = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TroLyLiquid3D::WakeTriggerCpu")
            partial.acquire(8000L)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
                @Suppress("DEPRECATION")
                val screenLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                    "TroLyLiquid3D::ScreenWake"
                )
                screenLock.acquire(8000L)
            }
        } catch (_: Exception) {
        }

        val appIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("open_tab", 3)
            putExtra("hotword_triggered", true)
            putExtra("start_listening", true)
        }

        try {
            val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val fullScreenPi = PendingIntent.getActivity(this, 3009, appIntent, pendingFlags)

            val nm = getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null && nm.getNotificationChannel("troly_alerts_channel") == null) {
                val alertChannel = NotificationChannel(
                    "troly_alerts_channel",
                    "Thông báo Trợ Lý Liquid 3D",
                    NotificationManager.IMPORTANCE_HIGH
                )
                nm.createNotificationChannel(alertChannel)
            }

            val wakeNotif = NotificationCompat.Builder(this, "troly_alerts_channel")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Trợ Lý Liquid 3D")
                .setContentText("Dạ em nghe • Đang chờ lệnh của anh")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setAutoCancel(true)
                .setTimeoutAfter(6000L)
                .setFullScreenIntent(fullScreenPi, true)
                .setContentIntent(fullScreenPi)
                .build()

            nm?.notify(3009, wakeNotif)
        } catch (_: Exception) {
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val opts = ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                startActivity(appIntent, opts.toBundle())
            } else {
                startActivity(appIntent)
            }
        } catch (_: Exception) {
        }
    }

    private fun setOverlayListening(listening: Boolean) {
        val intent = Intent(this, FloatingBubbleService::class.java).apply {
            action = FloatingBubbleService.ACTION_SET_LISTENING
            putExtra("listening", listening)
        }
        startOverlayServiceSafely(intent)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        try {
            val restartIntent = Intent(applicationContext, AssistantForegroundService::class.java).apply {
                setPackage(packageName)
            }
            val pi = PendingIntent.getService(
                applicationContext,
                1002,
                restartIntent,
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
            )
            val alarm = applicationContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarm.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 1200L, pi)
        } catch (_: Exception) {
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        isRunning = false
        isHotwordActive = false
        stopRecognizerNow()
        AudioCoordinator.onHotwordServiceDisabled(this)
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Trợ Lý Liquid 3D (24/7)",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Trợ lý đang nghe OK trợ lý và đọc thông báo nền 24/24"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildStickyNotification(subtitle: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Trợ Lý Liquid 3D đang trực 24/7")
            .setContentText(subtitle)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .build()
    }

    private fun startForegroundSafely(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                var fgType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                if (hasMicPermission()) {
                    fgType = fgType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                    fgType = fgType or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                }
                ServiceCompat.startForeground(this, NOTIF_ID, notification, fgType)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (_: Exception) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceCompat.startForeground(
                        this,
                        NOTIF_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    )
                } else {
                    startForeground(NOTIF_ID, notification)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun updateNotification(subtitle: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildStickyNotification(subtitle))
        } catch (_: Exception) {
        }
    }
}
