package ai.miniskydive.app

import ai.miniskydive.app.brain.ActionCommand
import ai.miniskydive.app.brain.LiveTranscript
import ai.miniskydive.app.brain.PasswordGuard
import ai.miniskydive.app.brain.TranscriptHistory
import ai.miniskydive.app.service.PasswordFieldDetector
import android.text.InputType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TranscriptHistoryTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val file by lazy { File(folder.root, "history.json") }
    private var now = 1_000_000L
    private var isEnabled = true
    private var isPasswordFocused = false
    private val guard = PasswordGuard({ now }) { isPasswordFocused }

    /** A fresh instance reads the file again, like the app after a restart. */
    private fun open() = TranscriptHistory(file, { now }) { isEnabled }

    /** Finish an utterance the way the service does. */
    private fun TranscriptHistory.hear(text: String) = if (guard.maySaveSpeech()) begin(text) else null

    @Test
    fun entriesKeepTimeWordsAndActionsAcrossRestart() {
        val history = open()
        val entry = history.begin("Open settings")
        history.addAction(entry, "Opened settings")

        val item = open().items().single()
        assertEquals(TranscriptHistory.Item(now, "Open settings", listOf("Opened settings")), item)
    }

    @Test
    fun sizeLimitDropsTheOldestEntries() {
        val history = open()
        val first = history.begin("request 0")
        for (i in 1..TranscriptHistory.MAX_ENTRIES + 4) history.begin("request $i")
        history.addAction(first, "late action")

        val saved = open().items()
        assertEquals(TranscriptHistory.MAX_ENTRIES, saved.size)
        assertEquals("request 5", saved.first().heard)
        assertEquals("request ${TranscriptHistory.MAX_ENTRIES + 4}", saved.last().heard)
        assertFalse(file.readText().contains("late action"))
    }

    @Test
    fun oneEntryCannotGrowWithoutLimit() {
        val history = open()
        val entry = history.begin("x".repeat(TranscriptHistory.MAX_TEXT + 1))
        repeat(TranscriptHistory.MAX_ACTIONS + 1) { history.addAction(entry, "tap") }

        val item = open().items().single()
        assertEquals(TranscriptHistory.MAX_TEXT, item.heard.length)
        assertEquals(TranscriptHistory.MAX_ACTIONS, item.actions.size)
    }

    @Test
    fun clearRemovesEverythingEvenWhileATaskIsRunning() {
        val history = open()
        val running = history.begin("secret plan")
        history.clear()
        history.addAction(running, "secret action")

        assertTrue(history.items().isEmpty())
        assertTrue(open().items().isEmpty())
        assertFalse(file.readText().contains("secret"))
    }

    @Test
    fun offStopsSavingRequestsAndActions() {
        val history = open()
        val running = history.begin("before")
        isEnabled = false
        history.addAction(running, "after off")
        assertNull(history.begin("while off"))

        assertEquals(listOf(TranscriptHistory.Item(now, "before", emptyList())), open().items())
    }

    @Test
    fun passwordFocusedAtAnyPointWhileSpeakingIsNeverSaved() {
        val history = open()

        isPasswordFocused = true
        guard.onSpeechStart()
        assertNull(history.hear("focused the whole time"))

        guard.onSpeechStart()
        isPasswordFocused = false
        now += 40_000
        assertNull(history.hear("focus left while still talking"))

        now += 60_000
        guard.onSpeechStart()
        isPasswordFocused = true
        guard.check()
        isPasswordFocused = false
        now += 60_000
        assertNull(history.hear("focus came and went while talking"))

        assertFalse(file.exists())
    }

    @Test
    fun lateTextFromBeforeAPasswordFieldClosedIsNotSaved() {
        val history = open()
        isPasswordFocused = true
        guard.onSpeechStart()
        isPasswordFocused = false
        now += 20_000
        guard.onSpeechStart()
        now += 1_000
        assertNull(history.hear("late password text"))

        now += PasswordGuard.SETTLE_MS
        guard.onSpeechStart()
        assertEquals("scroll down", history.hear("scroll down")?.heard)
    }

    @Test
    fun passwordTypesAreRecognizedAndTypedPasswordsAreHidden() {
        val text = InputType.TYPE_CLASS_TEXT
        assertTrue(PasswordFieldDetector.isPasswordInputType(text or InputType.TYPE_TEXT_VARIATION_PASSWORD))
        assertTrue(PasswordFieldDetector.isPasswordInputType(text or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD))
        assertTrue(PasswordFieldDetector.isPasswordInputType(text or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD))
        assertTrue(PasswordFieldDetector.isPasswordInputType(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD))
        assertFalse(PasswordFieldDetector.isPasswordInputType(text or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS))
        assertFalse(PasswordFieldDetector.isPasswordInputType(InputType.TYPE_CLASS_NUMBER))

        val typed = ActionCommand(verb = "type", raw = "type \"hunter2\"", text = "hunter2")
        assertFalse(TranscriptHistory.describe(typed, hideText = true).contains("hunter2"))
        assertEquals("Typed \"hunter2\"", TranscriptHistory.describe(typed))
    }

    @Test
    fun damagedFileStartsEmptyInsteadOfCrashing() {
        file.writeText("[{\"time\":")
        assertTrue(open().items().isEmpty())
    }

    @Test
    fun liveTranscriptJoinsPiecesWithAndWithoutPartialText() {
        val live = LiveTranscript()
        live.onSpeechStart()
        assertEquals(LiveTranscript.WAITING, live.pending)
        live.onPartial("Open")
        live.onSpeechStart()
        live.onPartial("Open settings")
        assertEquals("Open settings", live.pending)
        live.onFinal("Open settings.")
        live.onSpeechStart()
        live.onFinal("Then scroll down.")

        assertEquals("Open settings. Then scroll down.", live.confirmed)
        assertEquals("", live.pending)

        live.onFinal("x".repeat(LiveTranscript.MAX_CHARS) + "newest")
        assertEquals(LiveTranscript.MAX_CHARS, live.confirmed.length)
        assertTrue(live.confirmed.endsWith("newest"))
    }
}
