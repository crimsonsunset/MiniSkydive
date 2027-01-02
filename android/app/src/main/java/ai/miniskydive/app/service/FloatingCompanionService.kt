package ai.miniskydive.app.service

import ai.miniskydive.app.R
import ai.miniskydive.app.brain.ActionCommand
import ai.miniskydive.app.brain.ActionParser
import ai.miniskydive.app.brain.AppPreferences
import ai.miniskydive.app.brain.BrainState
import ai.miniskydive.app.brain.ExecutorBridge
import ai.miniskydive.app.brain.GeminiLiveSession
import ai.miniskydive.app.brain.OpenAICompatibleClient
import ai.miniskydive.app.brain.PasswordGuard
import ai.miniskydive.app.brain.ScreenSnapshot
import ai.miniskydive.app.brain.SkydiveMobileBrain
import ai.miniskydive.app.brain.TaskTrace
import ai.miniskydive.app.brain.TranscriptHistory
import ai.miniskydive.app.ui.InkOverlayView
import ai.miniskydive.app.ui.LiveTranscriptOverlay
import ai.miniskydive.app.ui.MainActivity
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class FloatingCompanionService : Service(), ExecutorBridge {

    private lateinit var prefs: AppPreferences
    private lateinit var windowManager: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val transport = OpenAICompatibleClient()
    private lateinit var brain: SkydiveMobileBrain
    private lateinit var voiceController: VoiceInputController
    private lateinit var liveSession: GeminiLiveSession
    private lateinit var liveMicrophone: LiveMicrophone

    /** The mode the running service uses. Changes when settings are saved, without a restart. */
    private var isLiveMode = false
    private var microphoneForeground = false

    private lateinit var history: TranscriptHistory
    private val passwordGuard = PasswordGuard(isPasswordFocused = PasswordFieldDetector::isPasswordFocused)

    /** The saved request that new actions belong to, or null when it was not saved. */
    @Volatile
    private var historyEntry: TranscriptHistory.Entry? = null
    private var liveTranscript: LiveTranscriptOverlay? = null
    private var overlayHideCount = 0

    private var inkView: InkOverlayView? = null

    /** Root of the see-through window that holds [inkView] and the live transcript. */
    private var inkLayer: View? = null
    private var rootContainer: LinearLayout? = null
    private var rootParams: WindowManager.LayoutParams? = null
    private var bubbleCard: TextView? = null
    private var statusBadge: TextView? = null
    private var stopButton: TextView? = null
    private var ttsToggleBtn: TextView? = null
    private var controlBar: View? = null
    private var inputDrawer: LinearLayout? = null
    private var promptInput: EditText? = null
    private var hideBubbleRunnable: Runnable? = null
    private var ttsEngine: TextToSpeech? = null
    private val ttsReady = AtomicBoolean(false)
    private val ttsSpeaking = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = AppPreferences(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        history = TranscriptHistory.get(this)
        initTtsEngine()
        brain = SkydiveMobileBrain(
            bridge = this,
            settingsProvider = { prefs.load() },
            transport = transport,
        )
        voiceController = VoiceInputController(
            context = this,
            settingsProvider = { prefs.load() },
            transport = transport,
            isTtsSpeaking = { ttsSpeaking.get() || (ttsEngine?.isSpeaking == true) },
            onSpeechStart = {
                mainHandler.post {
                    if (!isRunningService || !brain.isLiveListening()) return@post
                    passwordGuard.onSpeechStart()
                    liveTranscript?.onSpeechStart()
                    stopTts()
                    brain.onVoiceSpeechDetected()
                }
            },
            onTranscript = { text, isPartial ->
                mainHandler.post {
                    if (!isRunningService || !brain.isLiveListening()) return@post
                    if (isPartial) {
                        // Display only: the brain can act on partial text, which could run a half-heard command.
                        liveTranscript?.onPartial(text)
                        return@post
                    }
                    stopTts()
                    liveTranscript?.onFinal(text)
                    if (ActionParser.matchPauseListening(text)) {
                        historyEntry = null
                        brain.onUserUtterance(text)
                        return@post
                    }
                    historyEntry = if (passwordGuard.maySaveSpeech()) history.begin(text) else null
                    brain.onUserUtterance(text)
                }
            },
            onStatusError = { err ->
                mainHandler.post {
                    if (!isRunningService) return@post
                    showFloatingBubble(err, autoHideMs = 6000L)
                }
            }
        )
        createLiveMode()
    }

    /** Build the Gemini Live session and its microphone. Neither does anything until live mode is turned on. */
    private fun createLiveMode() {
        liveSession = GeminiLiveSession(
            bridge = this,
            settingsProvider = { prefs.load() },
            onStreamingChanged = { isStreaming -> showLiveStreaming(isStreaming) },
            onHeard = { text ->
                liveTranscript?.onFinal(text)
                historyEntry = if (passwordGuard.maySaveSpeech()) history.begin(text) else null
            },
        )
        liveMicrophone = LiveMicrophone(
            context = this,
            isReplyPlaying = { ttsSpeaking.get() },
            onSpeechStart = { preRoll ->
                mainHandler.post {
                    // Speech after a pause can join the running request, so it must not count as a new, clean utterance.
                    if (liveSession.willJoinCurrentRequest()) passwordGuard.check() else passwordGuard.onSpeechStart()
                    historyEntry = null
                    stopTts()
                    if (brain.isRunning()) brain.interrupt("live_speech", silent = true)
                    liveSession.onSpeechStart(preRoll)
                }
            },
            onSpeechAudio = { pcm -> liveSession.onSpeechAudio(pcm) },
            onSpeechEnd = { liveSession.onSpeechEnd() },
            onError = { err -> mainHandler.post { showFloatingBubble(err, autoHideMs = 6000L) } },
        )
    }

    /** Stop whichever mode is acting right now. */
    private fun interruptTask(reason: String, silent: Boolean = false) {
        liveSession.stop()
        brain.interrupt(reason, silent)
    }

    /** Switch between screenshot mode and live mode after the setting changed. */
    private fun applySelectedMode() {
        val wantsLive = prefs.load().liveModeEnabled
        if (wantsLive == isLiveMode) return
        interruptTask("mode_switch", silent = true)
        setVoiceLive(false)
        isLiveMode = wantsLive
        setVoiceLive(microphoneForeground)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                shutdownAndExit()
                return START_NOT_STICKY
            }
            ACTION_INTERRUPT_TASK -> {
                closeInputDrawer()
                stopTts()
                interruptTask("notification_stop")
            }
            ACTION_RUN_COMMAND -> {
                if (!isRunningService) startCompanion()
                if (intent.getBooleanExtra(EXTRA_FRESH, false)) brain.memory.clear()
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                if (text.isNotBlank()) {
                    liveSession.stop()
                    historyEntry = if (passwordGuard.check()) null else history.begin(text)
                }
                brain.onUserUtterance(text)
            }
            else -> {
                if (!isRunningService) {
                    startCompanion()
                } else {
                    if (!microphoneForeground && hasMicPermission()) {
                        microphoneForeground = promoteToForeground()
                        if (microphoneForeground) setVoiceLive(true)
                    }
                    applySelectedMode()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startCompanion() {
        microphoneForeground = promoteToForeground()
        if (Settings.canDrawOverlays(this)) {
            installOverlayWindows()
        }

        MiniSkydiveAccessibilityService.overlayVisibilityHook = { visible ->
            mainHandler.post {
                // Count, because a cancelled capture can ask to show again while the next one still needs them hidden.
                overlayHideCount = (overlayHideCount + if (visible) -1 else 1).coerceAtLeast(0)
                // Alpha, not visibility: hiding a window goes through the window manager and can miss the screenshot.
                val alpha = if (overlayHideCount == 0) 1f else 0f
                rootContainer?.alpha = alpha
                inkLayer?.alpha = alpha
            }
        }
        MiniSkydiveAccessibilityService.focusChangeHook = { passwordGuard.check() }

        isRunningService = true
        isLiveMode = prefs.load().liveModeEnabled
        if (microphoneForeground && !isLiveMode) voiceController.prewarmAsync()
        setVoiceLive(microphoneForeground)
    }

    private fun shutdownAndExit() {
        isRunningService = false
        MiniSkydiveAccessibilityService.overlayVisibilityHook = null
        MiniSkydiveAccessibilityService.focusChangeHook = null
        mainHandler.removeCallbacksAndMessages(null)
        shutdownTts()
        voiceController.release()
        liveMicrophone.release()
        liveSession.shutdown()
        brain.shutdown()
        removeOverlayWindows()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    override fun onDestroy() {
        isRunningService = false
        MiniSkydiveAccessibilityService.overlayVisibilityHook = null
        MiniSkydiveAccessibilityService.focusChangeHook = null
        mainHandler.removeCallbacksAndMessages(null)
        shutdownTts()
        voiceController.release()
        liveMicrophone.release()
        liveSession.shutdown()
        brain.shutdown()
        removeOverlayWindows()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun promoteToForeground(): Boolean {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "${getString(R.string.app_name)} voice assistant",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)

        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val interruptIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, FloatingCompanionService::class.java).setAction(ACTION_INTERRUPT_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, FloatingCompanionService::class.java).setAction(ACTION_STOP_SERVICE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notif = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("Floating controls are on · Tap to stop or exit")
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, "Stop action", interruptIntent).build())
            .addAction(Notification.Action.Builder(null, "Exit", stopIntent).build())
            .setOngoing(true)
            .build()

        if (hasMicPermission()) {
            try {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                return true
            } catch (_: SecurityException) {
                // The app may have left the foreground before Android granted microphone access.
            }
        }
        @Suppress("DEPRECATION") // NONE is allowed for a non-recording service on Android 13 and earlier.
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
        }
        startForeground(NOTIF_ID, notif, overlayType)
        return false
    }

    private fun setVoiceLive(enable: Boolean) {
        if (enable && !hasMicPermission()) {
            brain.setLiveListening(false)
            showFloatingBubble("Allow microphone access in the app first", autoHideMs = 5000L)
            return
        }
        if (enable && !microphoneForeground) {
            showFloatingBubble("Open the app and tap Save and start to turn on voice", autoHideMs = 5000L)
            return
        }
        brain.setLiveListening(enable)
        if (!enable) {
            voiceController.stop()
            liveMicrophone.stop()
            liveSession.disable()
        } else if (isLiveMode) {
            if (!brain.isRunning()) historyEntry = null
            liveSession.start()
            liveMicrophone.start()
        } else {
            voiceController.start()
        }
    }

    private fun installOverlayWindows() {
        if (rootContainer != null) return

        val ink = InkOverlayView(this)
        val inkLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        val transcript = LiveTranscriptOverlay(this)
        val layer = transcript.wrap(ink)
        windowManager.addView(layer, inkLp)
        inkView = ink
        inkLayer = layer
        liveTranscript = transcript

        val container = object : LinearLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
                if (event?.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP &&
                    inputDrawer?.visibility == View.VISIBLE
                ) {
                    closeInputDrawer()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE && inputDrawer?.visibility == View.VISIBLE) {
                    closeInputDrawer()
                }
                false
            }
        }

        val bubble = TextView(this).apply {
            visibility = View.GONE
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            maxLines = 12
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = roundedBg("#EE111827", "#6366F1", radiusDp = 16f, strokeDp = 1.3f)
            setOnClickListener { visibility = View.GONE }
        }
        val bubbleLp = LinearLayout.LayoutParams(dp(320), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        }
        container.addView(bubble, bubbleLp)
        bubbleCard = bubble

        val drawer = buildTextInputDrawer()
        drawer.visibility = View.GONE
        val drawerLp = LinearLayout.LayoutParams(dp(320), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        }
        container.addView(drawer, drawerLp)
        inputDrawer = drawer

        val capsule = DraggableBar(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(barDp(10), barDp(7), barDp(10), barDp(7))
            background = roundedBg("#F00F172A", "#6366F1", radiusDp = 28f * barScale, strokeDp = 1.4f)
        }

        val badge = TextView(this).apply {
            text = "● Listening"
            setTextColor(Color.parseColor("#10B981"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f * barScale)
            paint.isFakeBoldText = true
            setPadding(barDp(10), barDp(5), barDp(10), barDp(5))
            background = roundedBg("#2610B981", "#10B981", radiusDp = 18f * barScale, strokeDp = 1f)
            setOnClickListener {
                stopTts()
                if (brain.isRunning() || liveSession.isRunning()) {
                    closeInputDrawer()
                    interruptTask("capsule_badge_stop")
                    setVoiceLive(false)
                } else if (brain.isLiveListening()) {
                    brain.interrupt("pause_toggle", silent = true)
                    setVoiceLive(false)
                } else {
                    setVoiceLive(true)
                }
            }
        }
        capsule.addView(badge)
        statusBadge = badge

        val stopBtn = TextView(this).apply {
            text = "■ Stop"
            visibility = View.GONE
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * barScale)
            paint.isFakeBoldText = true
            setPadding(barDp(10), barDp(5), barDp(10), barDp(5))
            background = roundedBg("#E11D48", "#FB7185", radiusDp = 16f * barScale, strokeDp = 1f)
            setOnClickListener {
                closeInputDrawer()
                stopTts()
                interruptTask("floating_stop_btn")
            }
        }
        val stopLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = barDp(6) }
        capsule.addView(stopBtn, stopLp)
        stopButton = stopBtn

        val ttsBtn = pillIconButton(if (prefs.load().ttsEnabled) "🔊" else "🔇", barScale) {
            val cur = prefs.load()
            val next = !cur.ttsEnabled
            prefs.save(cur.copy(ttsEnabled = next))
            if (!next) stopTts()
            ttsToggleBtn?.text = if (next) "🔊" else "🔇"
            showFloatingBubble(if (next) "Spoken replies on" else "Spoken replies off", autoHideMs = 2500L)
        }
        ttsToggleBtn = ttsBtn
        val pinBtn = pillIconButton("📌", barScale) {}
        stylePinButton(pinBtn, prefs.isBarPinned)
        pinBtn.setOnClickListener {
            val isPinned = !prefs.isBarPinned
            prefs.isBarPinned = isPinned
            stylePinButton(pinBtn, isPinned)
            showFloatingBubble(if (isPinned) "Bar pinned here" else "Bar unpinned. Drag it anywhere", autoHideMs = 2500L)
        }
        val kbdBtn = pillIconButton("⌨", barScale) {
            toggleInputDrawer()
        }
        val setBtn = pillIconButton("⚙", barScale) {
            closeInputDrawer()
            val i = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(i)
        }
        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#FDA4AF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f * barScale)
            paint.isFakeBoldText = true
            setPadding(barDp(9), barDp(5), barDp(9), barDp(5))
            background = roundedBg("#2AE11D48", "#FB7185", radiusDp = 15f * barScale, strokeDp = 1f)
            setOnClickListener { shutdownAndExit() }
        }
        capsule.addView(ttsBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = barDp(6) })
        capsule.addView(pinBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = barDp(5) })
        capsule.addView(kbdBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = barDp(5) })
        capsule.addView(setBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = barDp(5) })
        capsule.addView(closeBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = barDp(5) })

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            val (savedX, savedY) = prefs.barPosition ?: (0 to dp(46))
            x = savedX
            y = savedY
        }

        // Without its own width the bar would be cut to the width of the bubble.
        container.addView(
            capsule,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        windowManager.addView(container, lp)
        rootContainer = container
        rootParams = lp
        controlBar = capsule

        // Posted, because a new layout cannot be requested during a layout pass.
        val onLayout = View.OnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            val isResized = r - l != oldR - oldL || b - t != oldB - oldT
            if (isResized) mainHandler.post { moveBar(lp.x, lp.y) }
        }
        layer.addOnLayoutChangeListener(onLayout)
        container.addOnLayoutChangeListener(onLayout)
    }

    /** Moves the control bar, keeps it on the screen and keeps the transcript next to it. */
    private fun moveBar(x: Int, y: Int) {
        val container = rootContainer ?: return
        val lp = rootParams ?: return
        val layer = inkLayer ?: return
        val bar = controlBar ?: return
        if (layer.height == 0 || bar.height == 0) return
        val maxX = ((layer.width - bar.width) / 2).coerceAtLeast(0)
        val newX = x.coerceIn(-maxX, maxX)
        val newY = y.coerceIn(dp(12), (layer.height - bar.height).coerceAtLeast(dp(12)))
        if (newX != lp.x || newY != lp.y) {
            lp.x = newX
            lp.y = newY
            try {
                windowManager.updateViewLayout(container, lp)
            } catch (_: Exception) {
            }
        }
        // The window also holds the reply bubble and the text box, so the transcript goes above those too.
        val top = (layer.height - newY - container.height).coerceAtLeast(0)
        liveTranscript?.placeNextTo(top, top + container.height, newX)
    }

    /** Shows whether the control bar is pinned. */
    private fun stylePinButton(button: TextView, isPinned: Boolean) {
        button.background = if (isPinned) {
            roundedBg("#4F46E5", "#A5B4FC", radiusDp = 15f * barScale, strokeDp = 1f)
        } else {
            roundedBg("#1E293B", "#475569", radiusDp = 15f * barScale, strokeDp = 1f)
        }
        button.contentDescription = if (isPinned) "Unpin the bar" else "Pin the bar"
    }

    private fun buildTextInputDrawer(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBg("#F2111827", "#38BDF8", radiusDp = 16f, strokeDp = 1.2f)
        }
        val input = EditText(this).apply {
            hint = "Type a command…"
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setSingleLine(true)
            background = null
        }
        promptInput = input
        box.addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val sendBtn = pillIconButton("Send") {
            val txt = input.text?.toString()?.trim().orEmpty()
            if (txt.isNotEmpty()) {
                input.setText("")
                closeInputDrawer()
                // Typed commands always use the screenshot model, because Gemini Live only links the screen to speech.
                liveSession.stop()
                stopTts()
                historyEntry = if (passwordGuard.check()) null else history.begin(txt)
                brain.onUserUtterance(txt, isPartial = false)
            }
        }
        val closeDrawerBtn = pillIconButton("✕") {
            closeInputDrawer()
        }
        box.addView(sendBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6) })
        box.addView(closeDrawerBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(5) })
        return box
    }

    private fun closeInputDrawer() {
        inputDrawer?.visibility = View.GONE
        setOverlayFocusable(false)
    }

    private fun toggleInputDrawer() {
        val drawer = inputDrawer ?: return
        val opening = drawer.visibility != View.VISIBLE
        if (opening) {
            drawer.visibility = View.VISIBLE
            setOverlayFocusable(true)
            promptInput?.requestFocus()
        } else {
            closeInputDrawer()
        }
    }

    private fun setOverlayFocusable(focusable: Boolean) {
        val container = rootContainer ?: return
        val lp = rootParams ?: return
        lp.flags = if (focusable) {
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
        try {
            windowManager.updateViewLayout(container, lp)
        } catch (_: Exception) {
        }
    }

    /** Control bar that can be dragged from anywhere, buttons included, unless it is pinned. */
    private inner class DraggableBar(context: Context) : LinearLayout(context) {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var startX = 0
        private var startY = 0
        private var touchX = 0f
        private var touchY = 0f
        private var isDragging = false

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = track(ev)

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            track(ev)
            return true
        }

        /** Follows the finger and returns whether this is a drag. */
        private fun track(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = rootParams?.x ?: 0
                    startY = rootParams?.y ?: 0
                    touchX = ev.rawX
                    touchY = ev.rawY
                    isDragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - touchX).toInt()
                    val dy = (touchY - ev.rawY).toInt()
                    if (!isDragging && !prefs.isBarPinned) isDragging = abs(dx) > slop || abs(dy) > slop
                    if (isDragging) moveBar(startX + dx, startY + dy)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (isDragging) rootParams?.let { prefs.barPosition = it.x to it.y }
                    isDragging = false
                }
            }
            return isDragging
        }
    }

    /** Small rounded button. Pass [barScale] as [scale] for buttons on the control bar. */
    private fun pillIconButton(label: String, scale: Float = 1f, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * scale)
            setPadding(dp(9 * scale), dp(5 * scale), dp(9 * scale), dp(5 * scale))
            background = roundedBg("#1E293B", "#475569", radiusDp = 15f * scale, strokeDp = 1f)
            setOnClickListener { onClick() }
        }

    private fun removeOverlayWindows() {
        rootContainer?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        rootContainer = null
        controlBar = null
        liveTranscript?.release()
        liveTranscript = null
        inkLayer?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        inkLayer = null
        inkView = null
    }

    private fun showFloatingBubble(message: String, autoHideMs: Long = 8000L) {
        val card = bubbleCard ?: return
        hideBubbleRunnable?.let { mainHandler.removeCallbacks(it) }
        card.text = message
        card.visibility = View.VISIBLE
        val r = Runnable { card.visibility = View.GONE }
        hideBubbleRunnable = r
        mainHandler.postDelayed(r, autoHideMs)
    }

    // MARK: - ExecutorBridge

    override suspend fun captureScreen(): ScreenSnapshot? {
        val svc = MiniSkydiveAccessibilityService.activeInstance ?: return null
        return svc.captureScreenSnapshot().also { trace.add("capture", ok = it != null) }
    }

    override suspend fun executeAction(cmd: ActionCommand, snapshot: ScreenSnapshot?): Boolean {
        val svc = MiniSkydiveAccessibilityService.activeInstance ?: return false
        trace.add("action", cmd.raw)
        val entry = historyEntry
        val description = TranscriptHistory.describe(cmd, hideText = passwordGuard.check())
        val isDone = try {
            svc.performCommand(cmd, snapshot) { px, py ->
                inkView?.showTouchRipple(px, py)
            }
        } catch (e: CancellationException) {
            history.addAction(entry, "$description (interrupted)")
            throw e
        }
        trace.add("action_end", cmd.verb, isDone)
        history.addAction(entry, if (isDone) description else "Failed: $description")
        return isDone
    }

    override fun onTaskStarted(goal: String) = trace.begin(goal, prefs.load().llmModel)

    override fun onTaskFinished() = trace.finish()

    override fun onOverlayCommand(cmd: ActionCommand, snapshot: ScreenSnapshot?) {
        history.addAction(historyEntry, TranscriptHistory.describe(cmd))
        val current = snapshot?.let { MiniSkydiveAccessibilityService.activeInstance?.atCurrentPosition(it) ?: it }
        inkView?.applyOverlayCommand(cmd, current)
    }

    override fun onAssistantSay(text: String) {
        trace.add("say", text)
        history.addAction(historyEntry, "Said: $text")
        mainHandler.post {
            showFloatingBubble(text, autoHideMs = 10_000L)
            speakAssistantReply(text)
        }
    }

    private fun initTtsEngine() {
        try {
            ttsEngine = TextToSpeech(applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    ttsReady.set(true)
                    ttsEngine?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            ttsSpeaking.set(true)
                        }

                        override fun onDone(utteranceId: String?) {
                            ttsSpeaking.set(false)
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            ttsSpeaking.set(false)
                        }

                        override fun onStop(utteranceId: String?, interrupted: Boolean) {
                            ttsSpeaking.set(false)
                        }
                    })
                }
            }
        } catch (_: Throwable) {
            ttsReady.set(false)
        }
    }

    private fun speakAssistantReply(rawText: String) {
        val cfg = prefs.load()
        ttsToggleBtn?.text = if (cfg.ttsEnabled) "🔊" else "🔇"
        if (!cfg.ttsEnabled || !ttsReady.get()) return
        val engine = ttsEngine ?: return
        val cleaned = rawText
            .replace(Regex("```[\\s\\S]*?```"), " ")
            .replace(Regex("[`*_#]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(320)
        if (cleaned.isEmpty()) return
        val hasCjk = cleaned.any { it.code in 0x4E00..0x9FFF }
        try {
            engine.language = if (hasCjk) Locale.SIMPLIFIED_CHINESE else Locale.US
        } catch (_: Exception) {
        }
        try {
            ttsSpeaking.set(true)
            engine.speak(cleaned, TextToSpeech.QUEUE_FLUSH, null, "skydive_${System.nanoTime()}")
        } catch (_: Exception) {
            ttsSpeaking.set(false)
        }
    }

    private fun stopTts() {
        ttsSpeaking.set(false)
        try {
            ttsEngine?.stop()
        } catch (_: Exception) {
        }
    }

    private fun shutdownTts() {
        stopTts()
        ttsReady.set(false)
        try {
            ttsEngine?.shutdown()
        } catch (_: Exception) {
        }
        ttsEngine = null
    }

    override fun onStateChanged(state: BrainState, detail: String) {
        trace.add("state", state.name)
        mainHandler.post {
            val (title, fg, border) = when (state) {
                BrainState.LISTENING -> Triple("● Listening", "#10B981", "#10B981")
                BrainState.WORKING -> Triple("● Working", "#38BDF8", "#38BDF8")
                BrainState.PLANNING -> Triple("● Checking", "#818CF8", "#818CF8")
                BrainState.PAUSED -> Triple("● Paused", "#F59E0B", "#F59E0B")
                BrainState.IDLE -> Triple("● Ready", "#94A3B8", "#64748B")
            }
            showBadge(title, fg, border, canStop = state == BrainState.WORKING || state == BrainState.PLANNING)
        }
    }

    /** Draws the status badge, and shows the Stop button while there is something to stop. */
    private fun showBadge(title: String, textColor: String, borderColor: String, canStop: Boolean) {
        val badge = statusBadge ?: return
        badge.text = title
        badge.setTextColor(Color.parseColor(textColor))
        badge.background = roundedBg("#240F172A", borderColor, radiusDp = 18f * barScale, strokeDp = 1f)
        stopButton?.visibility = if (canStop) View.VISIBLE else View.GONE
    }

    /** Red badge for exactly as long as voice or screen frames are being sent to Gemini. */
    private fun showLiveStreaming(isStreaming: Boolean) {
        if (isStreaming) {
            mainHandler.post { showBadge("● Streaming", "#FB7185", "#E11D48", canStop = true) }
        } else {
            mainHandler.post {
                if (brain.isRunning()) return@post
                onStateChanged(if (brain.isLiveListening()) BrainState.LISTENING else BrainState.PAUSED, "")
            }
        }
    }

    override fun annotateCrosshair(snapshot: ScreenSnapshot, frameX: Float, frameY: Float): ScreenSnapshot =
        MiniSkydiveAccessibilityService.annotateCrosshairOnJpeg(snapshot, frameX, frameY)

    override fun onExitRequested() {
        mainHandler.post { shutdownAndExit() }
    }

    /** Tear down the mic on the main thread; live-listening is cleared synchronously in the brain first. */
    override fun onPauseListeningRequested() {
        brain.setLiveListening(false)
        if (Looper.myLooper() == mainHandler.looper) {
            setVoiceLive(false)
        } else {
            mainHandler.post { setVoiceLive(false) }
        }
    }

    /** The control bar is twice as big on glasses and tablets. On a phone that would not fit. */
    private val barScale: Float
        get() = if (resources.configuration.smallestScreenWidthDp >= 600) 2f else 1f

    /** Converts a control bar size to pixels. */
    private fun barDp(v: Int): Int = dp(v * barScale)

    private fun dp(v: Int): Int = dp(v.toFloat())

    /** Converts dp to pixels. */
    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private fun roundedBg(fillHex: String, strokeHex: String, radiusDp: Float, strokeDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * resources.displayMetrics.density
            setColor(Color.parseColor(fillHex))
            setStroke((strokeDp * resources.displayMetrics.density).toInt().coerceAtLeast(1), Color.parseColor(strokeHex))
        }

    companion object {
        private const val CHANNEL_ID = "miniskydive_companion"
        private const val NOTIF_ID = 8790
        const val ACTION_STOP_SERVICE = "ai.miniskydive.app.STOP_COMPANION"
        const val ACTION_INTERRUPT_TASK = "ai.miniskydive.app.INTERRUPT_TASK"
        const val ACTION_RUN_COMMAND = "ai.miniskydive.app.RUN_COMMAND"
        const val EXTRA_TEXT = "text"
        const val EXTRA_FRESH = "fresh"

        val trace = TaskTrace()

        /** Called on the main thread when the companion starts or stops. */
        var runningChangeHook: (() -> Unit)? = null

        @Volatile
        var isRunningService: Boolean = false
            private set(value) {
                field = value
                runningChangeHook?.invoke()
            }
    }
}
