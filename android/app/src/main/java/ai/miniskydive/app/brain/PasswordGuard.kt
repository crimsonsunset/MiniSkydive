package ai.miniskydive.app.brain

/**
 * Decides whether spoken text may be saved. Text is blocked if a password field had focus at any point while it was
 * being spoken, even if focus moved away before the text arrived.
 *
 * Finished text does not say when it was spoken. So after a password field was seen, saving resumes only once a new
 * utterance has started without one, and [SETTLE_MS] have passed so no older text can still be on its way.
 * This can skip a harmless request right after a login. It never saves one it should not.
 */
class PasswordGuard(
    private val clock: () -> Long = System::currentTimeMillis,
    private val isPasswordFocused: () -> Boolean,
) {
    private var isBlocked = false
    private var cleanSpeechSince: Long? = null

    /** Look at the focused field now. Call on every focus change. Returns true if it is a password field. */
    fun check(): Boolean {
        val isFocused = isPasswordFocused()
        if (isFocused) {
            isBlocked = true
            cleanSpeechSince = null
        }
        return isFocused
    }

    /** Note that a new utterance started. */
    fun onSpeechStart() {
        if (!check() && isBlocked && cleanSpeechSince == null) cleanSpeechSince = clock()
    }

    /** True if speech that was just finished may be saved. */
    fun maySaveSpeech(): Boolean {
        if (check()) return false
        val since = cleanSpeechSince
        if (since != null && clock() - since >= SETTLE_MS) {
            isBlocked = false
            cleanSpeechSince = null
        }
        return !isBlocked
    }

    companion object {
        /** Longer than any speech engine takes to return text after the speaker stops. */
        const val SETTLE_MS = 15_000L
    }
}
