package ai.miniskydive.app.brain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Streams microphone audio to an OpenAI-compatible `/v1/realtime` WebSocket and reports words as they arrive.
 * Kotlin counterpart of `src/skydive_agent/audio/realtime_asr.py`.
 *
 * An utterance reaches [onFinal] only when the server confirms the whole of it. If the connection drops first,
 * the utterance is discarded and [onError] fires, so a half-heard command can never run.
 */
class RealtimeSpeechClient(
    private val scope: CoroutineScope,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val openSocket: (Request, WebSocketListener) -> WebSocket = { req, listener ->
        httpClient.newWebSocket(req, listener)
    },
) {
    private class Utterance {
        var itemId: String? = null
        var isCancelled = false
        val text = StringBuilder()
    }

    private val lock = Any()
    private val pending = ArrayDeque<Utterance>()
    private var current: Utterance? = null
    private var socket: WebSocket? = null
    private var socketKey: List<String> = emptyList()
    private var lastSample = 0f

    /** Open the socket ahead of time so the first utterance skips the handshake. */
    fun prewarm(settings: AgentSettings) = synchronized(lock) { connect(settings) }

    /** Start a new utterance. Audio sent before the handshake finishes is queued by OkHttp. */
    fun begin(settings: AgentSettings) = synchronized(lock) {
        connect(settings)
        lastSample = 0f
        current = Utterance().also { pending.addLast(it) }
    }

    /** Send 16 kHz mono samples for the current utterance. Does nothing once that utterance has failed. */
    fun append(samples16k: FloatArray) = synchronized(lock) {
        if (current == null) return@synchronized
        val pcm = resampleTo24kPcm(samples16k, lastSample)
        lastSample = samples16k.lastOrNull() ?: lastSample
        send(JSONObject().put("type", "input_audio_buffer.append").put("audio", pcm.toByteString().base64()))
    }

    /** Finish the current utterance and wait for its confirmed transcript. */
    fun commit() = synchronized(lock) {
        val utterance = current ?: return@synchronized
        current = null
        send(JSONObject().put("type", "input_audio_buffer.commit"))
        scope.launch {
            delay(FINAL_TIMEOUT_MS)
            synchronized(lock) {
                if (utterance in pending) fail("Speech service did not answer")
            }
        }
    }

    /** Discard the current utterance, for example when it was too quiet or the mic was lost. */
    fun cancel() = synchronized(lock) {
        val utterance = current ?: return@synchronized
        current = null
        utterance.isCancelled = true
        send(JSONObject().put("type", "input_audio_buffer.clear"))
    }

    /** Drop the socket and forget every utterance without reporting an error. */
    fun close() = synchronized(lock) { reset() }

    private fun connect(settings: AgentSettings) {
        val apiKey = settings.asrApiKey.ifBlank { settings.llmApiKey }
        val model = settings.asrModel.ifBlank { DEFAULT_MODEL }
        val key = listOf(settings.asrEndpoint, model, apiKey)
        if (socket != null && socketKey == key) return
        reset()
        val request = try {
            Request.Builder().url(realtimeUrl(settings.asrEndpoint)).apply {
                if (apiKey.isNotBlank()) header("Authorization", "Bearer $apiKey")
            }.build()
        } catch (_: IllegalArgumentException) {
            onError("The speech API URL is not valid")
            return
        }
        socketKey = key
        socket = openSocket(request, Listener())
        send(sessionUpdate(model))
    }

    private fun send(event: JSONObject) {
        socket?.send(event.toString())
    }

    private fun reset() {
        pending.clear()
        current = null
        socket?.cancel()
        socket = null
    }

    private fun fail(reason: String) {
        val lostCommand = pending.any { !it.isCancelled }
        reset()
        if (lostCommand) onError("$reason. Command not run, please say it again")
    }

    private fun utteranceFor(itemId: String): Utterance? =
        pending.firstOrNull { it.itemId == itemId }
            ?: pending.firstOrNull { it.itemId == null }?.also { it.itemId = itemId }

    private fun handleEvent(event: JSONObject) {
        val type = event.optString("type")
        val itemId = event.optString("item_id")
        when {
            type == "error" || type.endsWith("input_audio_transcription.failed") -> {
                val message = event.optJSONObject("error")?.optString("message").orEmpty().take(90)
                fail("Speech service error: ${message.ifBlank { "unknown" }}")
            }
            type == "input_audio_buffer.committed" -> utteranceFor(itemId)
            type == "input_audio_buffer.cleared" -> pending.firstOrNull { it.isCancelled }?.let { pending.remove(it) }
            type.endsWith("input_audio_transcription.delta") -> {
                val utterance = utteranceFor(itemId) ?: return
                utterance.text.append(event.optString("delta"))
                val text = utterance.text.trim().toString()
                if (!utterance.isCancelled && text.isNotEmpty()) onPartial(text)
            }
            type.endsWith("input_audio_transcription.completed") -> {
                val utterance = utteranceFor(itemId) ?: return
                pending.remove(utterance)
                send(JSONObject().put("type", "conversation.item.delete").put("item_id", itemId))
                if (!utterance.isCancelled) {
                    onFinal(OpenAICompatibleClient.cleanAsrTranscript(event.optString("transcript")))
                }
            }
        }
    }

    private inner class Listener : WebSocketListener() {
        /** Run [block] only if [webSocket] is still the live one, so a replaced socket cannot affect new speech. */
        private fun ifLive(webSocket: WebSocket, block: () -> Unit) = synchronized(lock) {
            if (webSocket === socket) block()
        }

        override fun onMessage(webSocket: WebSocket, text: String) = ifLive(webSocket) { handleEvent(JSONObject(text)) }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) =
            ifLive(webSocket) { fail("Speech connection lost") }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = ifLive(webSocket) {
            fail(if (response != null) "Speech service refused the connection (HTTP ${response.code})" else "Speech connection lost")
        }
    }

    companion object {
        const val DEFAULT_MODEL = "gpt-live-transcribe"
        private const val HOST_MODEL = "gpt-realtime-2.1"
        private const val FINAL_TIMEOUT_MS = 6000L

        private val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .pingInterval(5, TimeUnit.SECONDS)
                .build()
        }

        /** True when the speech URL is a realtime WebSocket rather than an HTTP upload URL. */
        fun isRealtimeEndpoint(endpoint: String): Boolean =
            endpoint.substringBefore('?').trimEnd('/').endsWith("/realtime")

        private fun realtimeUrl(endpoint: String): String {
            if ("model=" in endpoint) return endpoint
            return endpoint + (if ('?' in endpoint) "&" else "?") + "model=$HOST_MODEL"
        }

        private fun sessionUpdate(model: String): JSONObject {
            val transcription = JSONObject().put("model", model)
            if (model == "gpt-transcribe" || model == DEFAULT_MODEL) {
                transcription.put("languages", JSONArray().put("en"))
            } else {
                transcription.put("language", "en")
            }
            val input = JSONObject()
                .put("format", JSONObject().put("type", "audio/pcm").put("rate", 24000))
                .put("transcription", transcription)
                .put("turn_detection", JSONObject.NULL)
            val session = JSONObject()
                .put("type", "realtime")
                .put("output_modalities", JSONArray().put("text"))
                .put("audio", JSONObject().put("input", input))
            return JSONObject().put("type", "session.update").put("session", session)
        }

        /** Linear 16 kHz to 24 kHz PCM16. [previous] is the sample before this block, so blocks join without clicks. */
        fun resampleTo24kPcm(samples: FloatArray, previous: Float): ByteArray {
            val outCount = samples.size * 3 / 2
            val out = ByteBuffer.allocate(outCount * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (k in 0 until outCount) {
                val index = k * 2 / 3
                val fraction = (k * 2 % 3) / 3f
                val left = if (index == 0) previous else samples[index - 1]
                val value = left + (samples[index] - left) * fraction
                out.putShort((value.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort())
            }
            return out.array()
        }
    }
}
