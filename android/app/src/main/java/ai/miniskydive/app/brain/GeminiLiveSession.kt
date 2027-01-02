package ai.miniskydive.app.brain

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * Runs spoken requests through Gemini 4 Live, which hears the user and sees the screen in one connection.
 *
 * Every step gets its own connection. Gemini Live ties the screen to the first spoken turn, so a later step in the same
 * connection aims at the old screen. Follow-up steps replay the request audio with the new screen and the actions so far.
 * A spare connection is kept open to hide the connect time. Nothing is sent on it until it is used.
 * All state is confined to [scope]'s single thread.
 */
class GeminiLiveSession(
    private val bridge: ExecutorBridge,
    private val settingsProvider: () -> AgentSettings,
    private val onStreamingChanged: (Boolean) -> Unit,
    private val onHeard: (String) -> Unit,
    private val connector: LiveConnector = OpenRouterLiveConnector(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
) {
    private var isEnabled = false
    private var socket: LiveSocket? = null
    private var spare: LiveSocket? = null
    private var lastUsedAt = 0L

    @Volatile
    private var isStreaming = false
    private var isSpeaking = false
    private var lastFrame: ScreenSnapshot? = null
    private var frameLoop: Job? = null
    private var firstFrame: Job? = null
    private var commitJob: Job? = null
    private var actionJob: Job? = null
    private var watchdog: Job? = null

    /** The current request: what the user said and which actions already ran for it. */
    private val requestAudio = ByteArrayOutputStream()
    private val actionsSoFar = mutableListOf<String>()
    private var remaining = ""
    private var hasCallThisStep = false
    private var lastTap = ""
    private var sameTapCount = 0
    private val reply = StringBuilder()
    private var heardThisRequest = false
    private var pendingAction: JSONObject? = null

    /** True while a request is running, which is the only time audio or the screen is sent. */
    fun isRunning(): Boolean = isStreaming

    /**
     * True when the next [onSpeechStart] will extend the current request (speech resumed before the first action)
     * instead of replacing it. Call only from the main thread.
     */
    fun willJoinCurrentRequest(): Boolean = isStreaming && !hasCallThisStep && actionsSoFar.isEmpty()

    /** Turn live mode on and open a connection ahead of the first request. */
    fun start() = post {
        isEnabled = true
        lastUsedAt = SystemClock.elapsedRealtime()
        if (settingsProvider().liveApiKey.isBlank()) bridge.onAssistantSay(MISSING_KEY) else openSpare()
    }

    /** End the current request, close every connection and leave live mode. */
    fun disable() = post {
        isEnabled = false
        endRequest()
        closeSpare()
    }

    /** End the current request now. Closing its connection also drops any answer in progress. */
    fun stop() = post {
        if (!isStreaming) return@post
        log("stopped by user")
        endRequest()
    }

    /** Release everything. The session cannot be used again. */
    fun shutdown() {
        scope.cancel()
        isStreaming = false
        socket?.close()
        spare?.close()
        socket = null
        spare = null
    }

    /**
     * Start a new request, replacing any running one. [preRoll] is the audio from just before speech was detected.
     * Speech that resumes before the first action is the same sentence after a pause, so it extends the request.
     */
    fun onSpeechStart(preRoll: ByteArray) = post {
        if (!isEnabled) return@post
        val earlierAudio = if (isStreaming && !hasCallThisStep && actionsSoFar.isEmpty()) requestAudio.toByteArray() else ByteArray(0)
        cancelJobs()
        if (settingsProvider().liveApiKey.isBlank()) {
            endRequest()
            bridge.onAssistantSay(MISSING_KEY)
            return@post
        }
        val isJoin = earlierAudio.isNotEmpty()
        if (!isJoin) {
            heardThisRequest = false
            pendingAction = null
        }
        log(if (earlierAudio.isEmpty()) "speech start" else "speech resumed")
        isSpeaking = true
        lastFrame = null
        requestAudio.reset()
        actionsSoFar.clear()
        remaining = ""
        lastTap = ""
        sameTapCount = 0
        setStreaming(true)
        startStep(progress = "")
        sendSpeech(earlierAudio + preRoll)
        val first = scope.launch { sendFrame() }
        firstFrame = first
        frameLoop = scope.launch {
            first.join()
            while (isActive) {
                delay(FRAME_INTERVAL_MS)
                sendFrame()
            }
        }
    }

    /** Stream one chunk of speech. */
    fun onSpeechAudio(pcm16le: ByteArray) = post {
        if (isSpeaking) sendSpeech(pcm16le)
    }

    /** Ask Gemini to answer what was said. */
    fun onSpeechEnd() = post {
        if (!isSpeaking) return@post
        isSpeaking = false
        log("speech end")
        frameLoop?.cancel()
        commitJob = scope.launch {
            firstFrame?.join()
            socket?.send(LiveProtocol.commitAudio())
            restartWatchdog()
        }
    }

    // MARK: - Request lifecycle

    /** Move to an unused connection and tell it what was already done for this request. */
    private fun startStep(progress: String) {
        socket?.close()
        socket = spare ?: connect()
        spare = null
        hasCallThisStep = false
        reply.clear()
        lastUsedAt = SystemClock.elapsedRealtime()
        socket?.send(LiveProtocol.sessionUpdate(progress))
        openSpare()
    }

    /** Ask for the next action with the current screen and a replay of the request. */
    private suspend fun continueRequest() {
        val previous = lastFrame
        val frame = bridge.captureScreen()
        if (frame == null) {
            failRequest(NO_SCREEN)
            return
        }
        lastFrame = frame
        val isScreenUnchanged = previous?.jpegBytes?.contentEquals(frame.jpegBytes) == true
        startStep(LiveProtocol.describeProgress(actionsSoFar, remaining, isScreenUnchanged))
        socket?.send(LiveProtocol.videoFrame(frame.jpegBytes))
        sendAudio(requestAudio.toByteArray())
        socket?.send(LiveProtocol.commitAudio())
        restartWatchdog()
    }

    private fun cancelJobs() {
        listOf(frameLoop, firstFrame, commitJob, actionJob, watchdog).forEach { it?.cancel() }
    }

    private fun endRequest() {
        cancelJobs()
        isSpeaking = false
        socket?.close()
        socket = null
        reply.clear()
        requestAudio.reset()
        heardThisRequest = false
        pendingAction = null
        setStreaming(false)
    }

    private fun finishRequest() {
        val spoken = reply.toString().trim()
        log("request done steps=${actionsSoFar.size}")
        endRequest()
        if (spoken.isNotEmpty()) bridge.onAssistantSay(spoken)
    }

    private fun failRequest(message: String) {
        log("request failed: $message")
        endRequest()
        bridge.onAssistantSay(message)
    }

    private fun restartWatchdog() {
        watchdog?.cancel()
        watchdog = scope.launch {
            delay(ANSWER_TIMEOUT_MS)
            failRequest("Gemini Live did not answer. Stopped")
        }
    }

    private fun sendSpeech(pcm16le: ByteArray) {
        requestAudio.write(pcm16le)
        sendAudio(pcm16le)
    }

    private fun sendAudio(pcm16le: ByteArray) {
        for (start in pcm16le.indices step AUDIO_CHUNK_BYTES) {
            socket?.send(LiveProtocol.audio(pcm16le.copyOfRange(start, minOf(start + AUDIO_CHUNK_BYTES, pcm16le.size))))
        }
    }

    /** Send the current screen while the user speaks. The frame loop retries, so only a missing first frame matters. */
    private suspend fun sendFrame() {
        val frame = bridge.captureScreen()
        if (frame == null) {
            if (lastFrame == null) failRequest(NO_SCREEN)
            return
        }
        lastFrame = frame
        socket?.send(LiveProtocol.videoFrame(frame.jpegBytes))
    }

    private fun setStreaming(streaming: Boolean) {
        if (isStreaming == streaming) return
        isStreaming = streaming
        log(if (streaming) "streaming on" else "streaming off")
        onStreamingChanged(streaming)
    }

    // MARK: - Connection

    private fun openSpare() {
        if (isEnabled && spare == null) spare = connect()
    }

    private fun closeSpare() {
        spare?.close()
        spare = null
    }

    private fun connect(): LiveSocket {
        var opened: LiveSocket? = null
        val listener = object : LiveSocketListener {
            override fun onMessage(message: JSONObject) = post {
                if (socket === opened) onServerEvent(message)
            }

            override fun onClosed(reason: String) = post {
                if (spare === opened) onSpareClosed(reason) else if (socket === opened) onConnectionLost(reason)
            }
        }
        return connector.open(settingsProvider().liveApiKey, listener).also { opened = it }
    }

    /** The server drops unused connections in under a minute. Replace them only while the user is active. */
    private fun onSpareClosed(reason: String) {
        spare = null
        val isRecentlyUsed = SystemClock.elapsedRealtime() - lastUsedAt < KEEP_WARM_MS
        if (reason == "idle_timeout" && isRecentlyUsed) openSpare()
    }

    /** End the current action when the connection drops. The next request opens a new connection. */
    private fun onConnectionLost(reason: String) {
        failRequest("Live connection lost: ${reason.take(120)}. Stopped")
    }

    // MARK: - Server events

    private fun onServerEvent(event: JSONObject) {
        when (event.optString("type")) {
            "conversation.item.input_audio_transcription.completed" -> onTranscript(event.optString("transcript").trim())
            "response.function_call_arguments.done" -> onActionCall(event)
            "response.output_audio_transcript.delta" -> reply.append(event.optString("delta"))
            "response.done" -> if (!hasCallThisStep) finishRequest()
            "error" -> log("server error: ${event.optJSONObject("error")?.optString("message")}")
        }
    }

    private fun onTranscript(text: String) {
        // Follow-up steps replay the same audio, so only the first transcript is new.
        if (text.isEmpty() || actionsSoFar.isNotEmpty()) return
        if (ActionParser.matchInstantExit(text)) {
            endRequest()
            bridge.onExitRequested()
            return
        }
        // Speech that resumed after a pause is one transcript, so "open Settings. Stop" must stop too.
        val lastSentence = text.trimEnd('.', '!', '?').substringAfterLast(". ")
        if (ActionParser.matchInstantStop(text) || ActionParser.matchInstantStop(lastSentence)) {
            stop()
            return
        }
        onHeard(text)
        heardThisRequest = true
        startPendingAction()
    }

    private fun onActionCall(event: JSONObject) {
        // Further calls in the same answer were chosen before the screen changed.
        if (hasCallThisStep) return
        hasCallThisStep = true
        watchdog?.cancel()
        pendingAction = event
        startPendingAction()
    }

    /** Run the first action only after the heard transcript creates a history entry (#14). */
    private fun startPendingAction() {
        val event = pendingAction ?: return
        if (actionsSoFar.isEmpty() && !heardThisRequest) return
        pendingAction = null
        val arguments = try {
            JSONObject(event.optString("arguments"))
        } catch (_: Exception) {
            JSONObject()
        }
        remaining = arguments.optString("remaining")
        actionJob = scope.launch { runAction(arguments.optString("command"), LiveProtocol.isLastAction(remaining)) }
    }

    private suspend fun runAction(command: String, isLast: Boolean) {
        val frame = lastFrame ?: return
        val cmd = LiveProtocol.parseCommand(command)
        if (cmd?.verb == "done") {
            reply.clear()
            reply.append(cmd.text)
            finishRequest()
            return
        }
        if (actionsSoFar.size >= settingsProvider().maxSteps || (cmd != null && isRepeatedTap(cmd))) {
            failRequest("I got stuck on that one. Stopped")
            return
        }
        val isDone = when (cmd?.verb) {
            null -> false
            "wait" -> {
                delay(cmd.ms.toLong())
                true
            }
            else -> {
                log("action ${cmd.verb}")
                bridge.executeAction(LiveProtocol.toFramePixels(cmd, frame), frame)
            }
        }
        log("action ${cmd?.verb} finished ok=$isDone")
        actionsSoFar += if (isDone) "`$command`" else "`$command` (failed)"
        if (isLast && isDone) {
            finishRequest()
            return
        }
        delay(if (cmd?.verb in APP_SWITCH_VERBS) 1300L else 350L)
        continueRequest()
    }

    /** True on the third tap in a row at the same spot, which means the model is not getting anywhere. */
    private fun isRepeatedTap(cmd: ActionCommand): Boolean {
        val tap = if (cmd.verb == "click") cmd.raw else ""
        sameTapCount = if (tap.isNotEmpty() && tap == lastTap) sameTapCount + 1 else 0
        lastTap = tap
        return sameTapCount >= 2
    }

    private fun post(block: () -> Unit) {
        scope.launch { block() }
    }

    /** Timings only. Never log what the user said or typed. */
    private fun log(message: String) {
        Log.i("MiniSkydiveLive", message)
    }

    private companion object {
        const val MISSING_KEY = "Add an OpenRouter key for Gemini Live mode in the app first"
        const val NO_SCREEN = "I can't see the screen. Turn on the accessibility service first"
        const val FRAME_INTERVAL_MS = 1000L
        const val ANSWER_TIMEOUT_MS = 12_000L
        const val KEEP_WARM_MS = 5 * 60_000L
        const val AUDIO_CHUNK_BYTES = 3200 // 100 ms
        val APP_SWITCH_VERBS = setOf("open_app", "open_url")
    }
}
