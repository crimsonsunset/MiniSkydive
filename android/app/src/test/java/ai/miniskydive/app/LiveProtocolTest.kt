package ai.miniskydive.app

import ai.miniskydive.app.brain.LiveProtocol
import ai.miniskydive.app.brain.ScreenSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveProtocolTest {

    @Test
    fun `reads coordinates with commas and keeps commas in typed text`() {
        val tap = LiveProtocol.parseCommand("click 631, 91")!!
        assertEquals(631f, tap.x, 0f)
        assertEquals(91f, tap.y, 0f)
        assertEquals("Hi, Ada", LiveProtocol.parseCommand("type \"Hi, Ada\"")!!.text)
    }

    @Test
    fun `scroll_down moves to lower content and scroll_up moves back`() {
        assertTrue(LiveProtocol.parseCommand("scroll_down 150 700")!!.dy < 0)
        assertTrue(LiveProtocol.parseCommand("scroll_up 150 700")!!.dy > 0)
        assertNull(LiveProtocol.parseCommand("scroll_down"))
    }

    @Test
    fun `converts normalized coordinates to frame pixels`() {
        val frame = ScreenSnapshot(ByteArray(0), 1280, 800, 1920, 1200, seq = 1)
        val drag = LiveProtocol.toFramePixels(LiveProtocol.parseCommand("drag 500 100 1000 500")!!, frame)
        assertEquals(640f, drag.x, 0.01f)
        assertEquals(80f, drag.y, 0.01f)
        assertEquals(1280f, drag.x2, 0.01f)
        assertEquals(400f, drag.y2, 0.01f)
    }

    @Test
    fun `only an empty remainder ends the request`() {
        assertTrue(LiveProtocol.isLastAction(""))
        assertTrue(LiveProtocol.isLastAction("None."))
        assertFalse(LiveProtocol.isLastAction("tap Save"))
    }
}
