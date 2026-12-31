package ai.miniskydive.app.brain

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.TimeUnit

/** One open live connection. Messages sent before it finishes connecting are queued. */
interface LiveSocket {
    fun send(message: JSONObject)
    fun close()
}

interface LiveSocketListener {
    fun onMessage(message: JSONObject)

    /** Called once when the connection ends for any reason, including a refused connection. */
    fun onClosed(reason: String)
}

fun interface LiveConnector {
    fun open(apiKey: String, listener: LiveSocketListener): LiveSocket
}

/** Connects to Gemini 4 Live through OpenRouter's realtime endpoint, which speaks OpenAI Realtime events. */
class OpenRouterLiveConnector(
    private val httpClient: OkHttpClient = OpenAICompatibleClient.defaultHttpClient().newBuilder()
        .pingInterval(10, TimeUnit.SECONDS)
        .build(),
) : LiveConnector {

    override fun open(apiKey: String, listener: LiveSocketListener): LiveSocket {
        val request = Request.Builder().url(URL).header("Authorization", "Bearer $apiKey").build()
        val webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val message = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    return
                }
                listener.onMessage(message)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                listener.onClosed(reason.ifBlank { "code $code" })
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val refused = response?.let { OpenAICompatibleClient.formatHttpError(it.code, it.body?.string()) }
                listener.onClosed(refused ?: t.message ?: "network error")
            }
        })
        return object : LiveSocket {
            override fun send(message: JSONObject) {
                webSocket.send(message.toString())
            }

            override fun close() {
                // cancel() drops anything still queued, so audio is never sent after the user stops.
                if (webSocket.queueSize() > 0L) webSocket.cancel() else webSocket.close(1000, null)
            }
        }
    }

    private companion object {
        const val URL = "wss://openrouter.ai/api/alpha/realtime?model=google/gemini-4-live"
    }
}

/** Client events and coordinate conversion for the live session. */
object LiveProtocol {
    private const val INSTRUCTIONS =
        "You control an Android screen for the user. You hear the user and see the screen as video frames. " +
            "Carry out each request by calling the act tool, one action per call. " +
            "Coordinates are 0..1000 normalized: X is horizontal (0=left, 1000=right), Y is vertical (0=top, 1000=bottom). " +
            "Aim at the center of the target. " +
            "Look at the newest frame before you decide. Fill in `remaining` honestly: a plain tap, scroll or drag leaves nothing. " +
            "If the thing the user named is not visible yet, open the screen that leads to it and say in `remaining` " +
            "what to tap there. To open an app always use `open_app`. Do only what was asked, and never repeat an action that already worked. " +
            "Do not speak. To answer a question or explain why you cannot do something, use `done \"one short sentence\"`."

    private const val ACT_DESCRIPTION =
        "Run one action on the screen. `command` is exactly one line in one of these forms: " +
            "`click X Y`, `double_click X Y`, `long_press X Y`, `drag X1 Y1 X2 Y2`, " +
            "`scroll_down X Y` (shows lower content), `scroll_up X Y`, `scroll_left X Y`, `scroll_right X Y` (X Y must be inside the list to move), " +
            "`type \"text\"` (replaces the text of the focused field, so tap the right field first), `press back`, `press home`, `press enter`, " +
            "`open_app \"App name\"`, `open_url \"https://...\"`, `wait 500`, " +
            "`done` (the request is complete), `done \"short answer\"`."

    private const val PLAN_DESCRIPTION =
        "All steps this request needs from the current screen, in order. Name the exact item the user asked for. " +
            "Example: 1 tap Display, 2 tap Dark theme"

    private const val REMAINING_DESCRIPTION =
        "What the user asked for that will still not be done after this action, for example: tap X on the next screen. " +
            "Empty string if this action finishes the request."

    private val SCROLL_DISTANCES = mapOf(
        "scroll_down" to "0 -8",
        "scroll_up" to "0 8",
        "scroll_left" to "8 0",
        "scroll_right" to "-8 0",
    )

    private val NOTHING_REMAINING = setOf("", "none", "nothing", "done")

    /**
     * First message of every connection. Gemini Live accepts settings only once, so [progress] from earlier steps of
     * the same request goes in here too.
     */
    fun sessionUpdate(progress: String): JSONObject {
        val parameters = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject()
                    .put("plan", JSONObject().put("type", "string").put("description", PLAN_DESCRIPTION))
                    .put("command", JSONObject().put("type", "string"))
                    .put("remaining", JSONObject().put("type", "string").put("description", REMAINING_DESCRIPTION)),
            )
            .put("required", JSONArray().put("plan").put("command").put("remaining"))
        val actTool = JSONObject()
            .put("type", "function")
            .put("name", "act")
            .put("description", ACT_DESCRIPTION)
            .put("parameters", parameters)
        val input = JSONObject()
            .put("format", JSONObject().put("type", "audio/pcm").put("rate", 16000))
            .put("transcription", JSONObject())
            .put("turn_detection", JSONObject.NULL)
        val session = JSONObject()
            .put("type", "realtime")
            .put("instructions", INSTRUCTIONS + progress)
            .put("tools", JSONArray().put(actTool))
            .put("tool_choice", "auto")
            .put("audio", JSONObject().put("input", input))
        return event("session.update").put("session", session)
    }

    fun audio(pcm16le: ByteArray): JSONObject = event("input_audio_buffer.append").put("audio", base64(pcm16le))

    fun videoFrame(jpeg: ByteArray): JSONObject = event("input_video_buffer.append").put("video", base64(jpeg))

    /** Ends the spoken turn. Gemini Live starts answering without a separate `response.create`. */
    fun commitAudio(): JSONObject = event("input_audio_buffer.commit")

    /** Describe the steps already taken for a request, or return an empty string on the first step. */
    fun describeProgress(actions: List<String>, remaining: String, isScreenUnchanged: Boolean): String {
        if (actions.isEmpty()) return ""
        val unchanged = if (isScreenUnchanged) {
            " The screen did NOT change after the last action, so do not repeat it: a list that no longer scrolls is at its " +
                "end, and a tap that did nothing missed its target."
        } else {
            ""
        }
        val left = if (isLastAction(remaining)) "" else " Before the last action you noted this was left: $remaining."
        return " The user's request is already in progress. Actions already done, in order: ${actions.joinToString(", ")}." +
            "$left$unchanged The frame shows the screen now. Do only the next step, or call act with `done` if every part " +
            "of the request is complete."
    }

    /**
     * Parse one action line. Gemini often writes coordinates as `click 631, 91`, and it mixes up the sign of a scroll
     * distance, so live mode names the direction instead.
     */
    fun parseCommand(command: String): ActionCommand? {
        val line = if ('"' in command) command else command.replace(',', ' ')
        val words = line.trim().split(Regex("\\s+"))
        val distance = SCROLL_DISTANCES[words.first().lowercase()] ?: return ActionParser.parseLine(line)
        if (words.size < 3) return null
        return ActionParser.parseLine("scroll ${words[1]} ${words[2]} $distance")
    }

    /** True when the model says nothing is left to do after this action. */
    fun isLastAction(remaining: String): Boolean = remaining.trim().trimEnd('.').lowercase() in NOTHING_REMAINING

    /** Convert the model's 0..1000 coordinates to pixels of the frame it was looking at. */
    fun toFramePixels(cmd: ActionCommand, frame: ScreenSnapshot): ActionCommand {
        val scaleX = frame.width / 1000f
        val scaleY = frame.height / 1000f
        return cmd.copy(
            x = cmd.x * scaleX,
            y = cmd.y * scaleY,
            x2 = cmd.x2 * scaleX,
            y2 = cmd.y2 * scaleY,
            points = cmd.points.map { (x, y) -> x * scaleX to y * scaleY },
        )
    }

    private fun event(type: String): JSONObject = JSONObject().put("type", type)

    private fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
}
