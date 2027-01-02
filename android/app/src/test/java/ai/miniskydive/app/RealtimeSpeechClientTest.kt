package ai.miniskydive.app

import ai.miniskydive.app.brain.AgentSettings
import ai.miniskydive.app.brain.RealtimeSpeechClient
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RealtimeSpeechClientTest {
    private class FakeSocket(val listener: WebSocketListener, private val req: Request) : WebSocket {
        override fun request() = req
        override fun queueSize() = 0L
        override fun send(text: String) = true
        override fun send(bytes: ByteString) = true
        override fun close(code: Int, reason: String?) = true
        override fun cancel() {}

        fun event(type: String, item: String = "", key: String = "delta", value: String = "") =
            listener.onMessage(this, JSONObject().put("type", type).put("item_id", item).put(key, value).toString())
    }

    private val scope = TestScope()
    private val sockets = mutableListOf<FakeSocket>()
    private val partials = mutableListOf<String>()
    private val finals = mutableListOf<String>()
    private val errors = mutableListOf<String>()
    private val settings = AgentSettings(asrMode = "remote", asrEndpoint = "http://localhost/v1/realtime", asrModel = "")
    private val client = RealtimeSpeechClient(scope, partials::add, finals::add, errors::add) { req, listener ->
        FakeSocket(listener, req).also(sockets::add)
    }

    private val delta = "conversation.item.input_audio_transcription.delta"
    private val completed = "conversation.item.input_audio_transcription.completed"

    @Test
    fun partialsArriveBeforeTheFinalAndCancelledSpeechStaysSilent() {
        client.begin(settings)
        sockets[0].event(delta, "a", value = " Open")
        client.cancel()
        sockets[0].event(delta, "a", value = " late")
        sockets[0].event("input_audio_buffer.cleared")

        client.begin(settings)
        sockets[0].event(delta, "b", value = " Go")
        sockets[0].event(delta, "b", value = " home")
        assertTrue(finals.isEmpty())
        client.commit()
        sockets[0].event(completed, "b", "transcript", "Go home.")

        assertEquals(listOf("Open", "Go", "Go home"), partials)
        assertEquals(listOf("Go home."), finals)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun droppedConnectionReportsAndNeverDeliversTheHalfHeardCommand() {
        client.begin(settings)
        sockets[0].event(delta, "a", value = " Open settings and")
        sockets[0].listener.onFailure(sockets[0], IOException("reset"), null)
        client.append(FloatArray(512))
        client.commit()
        sockets[0].event(completed, "a", "transcript", "Open settings and")

        assertTrue(finals.isEmpty())
        assertEquals(1, errors.size)

        client.begin(settings)
        client.commit()
        sockets[1].event(completed, "b", "transcript", "Go back.")
        assertEquals(listOf("Go back."), finals)
    }

    @Test
    fun unansweredCommandTimesOut() {
        client.begin(settings)
        client.commit()
        scope.advanceTimeBy(7000)
        sockets[0].event(completed, "a", "transcript", "Go home.")
        assertEquals(1, errors.size)
        assertTrue(finals.isEmpty())
    }
}
