package ai.miniskydive.app.brain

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

/**
 * Runs spoken or typed requests through one Gemini 4 Live session that hears the user and sees the screen.
 *
 * The connection stays open between requests so the next one starts fast, but audio and screen frames are only sent
 * from the start of speech until the request is finished. All state is confined to [scope]'s single thread.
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
    private var contextTokens = 0

    @Volatile
    private var isStreaming = false
    private var isSpeaking = false

    /** False from the start of speech until the server confirms its end, so late calls from an old request are dropped. */
    private var acceptsCalls = false
    private var frameLoop: Job? = null
    private var firstFrame: Job? = null
    private var lastFrame: ScreenSnapshot? = null
    private var commitJob: Job? = null
    private var actionJob: Job? = null
    private var watchdog: Job? = null
    private var pendingCalls = 0
    private var steps = 0
    private var lastTap = ""
    private var sameTapCount = 0
    private val reply = StringBuilder()

    /** True while audio or the screen is being sent, which is also while a request is running. */
    fun isRunning(): Boolean = isStreaming

    fun start() = post {
        isEnabled = true
        connectIfNeeded()
    }

    /** End the current request, close the connection and leave live mode. */
    fun disable() = post {
        isEnabled = false
        endRequest()
        closeSocket()
    }

    /** Stop now. Closing the connection is the only way to make Gemini Live drop an answer in progress. */
    fun stop() = post {
        if (!isStreaming) return@post
        log("stopped by user")
        endRequest()
        closeSocket()
        connectIfNeeded()
    }

    fun shutdown() {
        socket?.close()
        socket = null
        scope.cancel()
    }

    fun onSpeechStart(preRoll: ByteArray) = post {
        if (!isEnabled || !beginRequest()) return@post
        isSpeaking = true
        log("speech start")
        socket?.send(LiveProtocol.audio(preRoll))
    }

    fun onSpeechAudio(pcm16le: ByteArray) = post {
        if (isSpeaking) socket?.send(LiveProtocol.audio(pcm16le))
    }

    fun onSpeechEnd() = post {
        if (!isSpeaking) return@post
        isSpeaking = false
        log("speech end")
        commitJob = scope.launch {
            firstFrame?.join()
            socket?.send(LiveProtocol.commitAudio())
            restartWatchdog()
        }
    }

    fun submitText(text: String) = post {
        // Typed text has no end-of-speech event to separate it from a running answer, so drop that answer first.
        if (isStreaming) closeSocket()
        if (!isEnabled || !beginRequest()) return@post
        commitJob = scope.launch {
            firstFrame?.join()
            acceptsCalls = true
            socket?.send(LiveProtocol.userText(text))
            socket?.send(LiveProtocol.createResponse())
            restartWatchdog()
        }
    }

    // MARK: - Request lifecycle

    /** Replace any running request with a new one and start sending the screen. Returns false without a connection. */
    private fun beginRequest(): Boolean {
        cancelRequestJobs()
        connectIfNeeded()
        if (socket == null) return false
        acceptsCalls = false
        pendingCalls = 0
        steps = 0
        lastTap = ""
        sameTapCount = 0
        reply.clear()
        setStreaming(true)
        val first = scope.launch { sendFrame() }
        firstFrame = first
        frameLoop = scope.launch {
            first.join()
            while (isActive) {
                delay(FRAME_INTERVAL_MS)
                sendFrame()
            }
        }
        return true
    }

    private fun endRequest() {
        cancelRequestJobs()
        isSpeaking = false
        acceptsCalls = false
        reply.clear()
        setStreaming(false)
    }

    private fun cancelRequestJobs() {
        listOf(frameLoop, firstFrame, commitJob, actionJob, watchdog).forEach { it?.cancel() }
        actionJob = null
    }

    private fun finishRequest() {
        val spoken = reply.toString().trim()
        log("request done steps=$steps contextTokens=$contextTokens")
        endRequest()
        if (spoken.isNotEmpty()) bridge.onAssistantSay(spoken)
        // Every answer is billed for the whole session so far, so start fresh before that gets expensive.
        if (contextTokens > MAX_CONTEXT_TOKENS) {
            closeSocket()
            connectIfNeeded()
        }
    }

    private fun failRequest(message: String) {
        log("request failed: $message")
        endRequest()
        closeSocket()
        bridge.onAssistantSay(message)
        connectIfNeeded()
    }

    private fun restartWatchdog() {
        watchdog?.cancel()
        if (!isStreaming || isSpeaking) return
        watchdog = scope.launch {
            // Gemini sometimes goes quiet after its last action instead of calling done.
            if (steps > 0 && pendingCalls == 0) {
                delay(QUIET_AFTER_ACTION_MS)
                log("no done after the last action")
                finishRequest()
            } else {
                delay(ANSWER_TIMEOUT_MS)
                failRequest("Gemini Live did not answer. Stopped")
            }
        }
    }

    private suspend fun sendFrame() {
        val frame = bridge.captureScreen()
        if (frame == null) {
            // The frame loop retries, so only a missing first frame ends the request.
            if (lastFrame == null) {
                scope.launch { failRequest("I can't see the screen. Turn on the MiniSkydive accessibility service first") }
            }
            return
        }
        if (!isStreaming) return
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

    private fun connectIfNeeded() {
        if (!isEnabled || socket != null) return
        val apiKey = settingsProvider().liveApiKey
        if (apiKey.isBlank()) {
            bridge.onAssistantSay("Add an OpenRouter key for live mode in MiniSkydive first")
            return
        }
        contextTokens = 0
        lastFrame = null
        var opened: LiveSocket? = null
        var hasOpened = false
        val listener = object : LiveSocketListener {
            override fun onOpen() = post {
                hasOpened = true
                log("connected")
            }

            override fun onMessage(message: JSONObject) = post {
                if (socket === opened) onServerEvent(message)
            }

            override fun onClosed(reason: String) = post {
                if (socket === opened) onConnectionLost(reason, hasOpened)
            }
        }
        opened = connector.open(apiKey, listener)
        socket = opened
        opened.send(LiveProtocol.sessionUpdate())
    }

    private fun closeSocket() {
        val closing = socket
        socket = null
        closing?.close()
    }

    /** End the current action when the connection drops. The next request opens a new connection. */
    private fun onConnectionLost(reason: String, hadOpened: Boolean) {
        log("connection closed: $reason")
        socket = null
        val wasRunning = isStreaming
        endRequest()
        if (!hadOpened) {
            bridge.onAssistantSay("Could not connect to Gemini Live: ${reason.take(120)}")
        } else if (wasRunning) {
            bridge.onAssistantSay("Live connection lost. Stopped")
        }
    }

    // MARK: - Server events

    private fun onServerEvent(event: JSONObject) {
        if (isStreaming && !isSpeaking) restartWatchdog()
        when (event.optString("type")) {
            "input_audio_buffer.speech_stopped" -> acceptsCalls = isStreaming && !isSpeaking
            "conversation.item.input_audio_transcription.completed" -> onTranscript(event.optString("transcript").trim())
            "response.function_call_arguments.done" -> onActionCall(event)
            "response.output_audio_transcript.delta" -> if (acceptsCalls) reply.append(event.optString("delta"))
            "response.done" -> onResponseDone(event.optJSONObject("response") ?: JSONObject())
            "openrouter.session.cost" -> log("session cost ${event.optDouble("cost_dollars")}")
            "error" -> log("server error: ${event.optJSONObject("error")?.optString("message")}")
        }
    }

    private fun onTranscript(text: String) {
        if (text.isEmpty() || !acceptsCalls) return
        if (ActionParser.matchInstantExit(text)) {
            endRequest()
            bridge.onExitRequested()
            return
        }
        if (ActionParser.matchInstantStop(text)) {
            stop()
            return
        }
        onHeard(text)
    }

    private fun onActionCall(event: JSONObject) {
        if (!acceptsCalls) return
        val arguments = try {
            JSONObject(event.optString("arguments"))
        } catch (_: Exception) {
            JSONObject()
        }
        val callId = event.optString("call_id")
        val previous = actionJob
        pendingCalls++
        actionJob = scope.launch {
            previous?.join()
            runAction(callId, arguments.optString("command"), LiveProtocol.isLastAction(arguments.optString("remaining")))
            pendingCalls--
            restartWatchdog()
        }
    }

    private suspend fun runAction(callId: String, command: String, isLast: Boolean) {
        val frame = lastFrame ?: return
        val cmd = ActionParser.parseLine(command)
        if (cmd == null) {
            socket?.send(LiveProtocol.actionResult(callId, false, "Unknown command. Use one of the listed forms."))
            return
        }
        if (cmd.verb == "done") {
            // Never answer this call: Gemini Live treats a result as a reason to keep acting.
            reply.clear()
            reply.append(cmd.text)
            finishRequest()
            return
        }
        steps++
        if (steps > settingsProvider().maxSteps || isRepeatedTap(cmd)) {
            scope.launch { failRequest("I got stuck on that one. Stopped") }
            return
        }
        log("action ${cmd.verb}")
        if (cmd.verb == "wait") delay(cmd.ms.toLong())
        val isDone = cmd.verb == "wait" || bridge.executeAction(LiveProtocol.toFramePixels(cmd, frame), frame)
        log("action ${cmd.verb} finished ok=$isDone")
        if (isLast && isDone) {
            // Left unanswered like `done`. Asking "is it finished?" made Gemini repeat finished actions.
            finishRequest()
            return
        }
        delay(if (cmd.verb in APP_SWITCH_VERBS) 1300L else 350L)
        sendFrame()
        val note = if (isDone) {
            "`$command` worked. The newest frame shows the result. If the request is complete, call done."
        } else {
            "`$command` failed. The newest frame shows the screen."
        }
        socket?.send(LiveProtocol.actionResult(callId, isDone, note))
    }

    /** True on the third tap in a row at the same spot, which means the model is not getting anywhere. */
    private fun isRepeatedTap(cmd: ActionCommand): Boolean {
        val tap = if (cmd.verb == "click") cmd.raw else ""
        sameTapCount = if (tap.isNotEmpty() && tap == lastTap) sameTapCount + 1 else 0
        lastTap = tap
        return sameTapCount >= 2
    }

    private fun onResponseDone(response: JSONObject) {
        response.optJSONObject("usage")?.let { contextTokens = it.optInt("input_tokens", contextTokens) }
        if (!acceptsCalls || pendingCalls > 0) return
        val output = response.optJSONArray("output")
        val hasCall = (0 until (output?.length() ?: 0)).any {
            output?.optJSONObject(it)?.optString("type") == "function_call"
        }
        if (!hasCall) finishRequest()
    }

    private fun post(block: () -> Unit) {
        scope.launch { block() }
    }

    /** Timings and costs only. Never log what the user said or typed. */
    private fun log(message: String) {
        Log.i("MiniSkydiveLive", message)
    }

    private companion object {
        const val FRAME_INTERVAL_MS = 1000L
        const val ANSWER_TIMEOUT_MS = 12_000L
        const val QUIET_AFTER_ACTION_MS = 5_000L
        const val MAX_CONTEXT_TOKENS = 20_000
        val APP_SWITCH_VERBS = setOf("open_app", "open_url")
    }
}
