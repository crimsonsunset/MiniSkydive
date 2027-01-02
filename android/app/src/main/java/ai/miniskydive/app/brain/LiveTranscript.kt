package ai.miniskydive.app.brain

/**
 * Text of the live transcript. Long speech arrives as several finished pieces, so pieces are joined until [reset].
 *
 * ponytail: partial text carries no utterance id, so if a new piece starts before the previous one is confirmed, the
 * older words can disappear until their final text arrives. Pass the id through `onTranscript` if that is noticeable.
 */
class LiveTranscript {
    /** Words the speech engine has confirmed. */
    var confirmed = ""
        private set

    /** Words still being recognized, or [WAITING] when speech was detected but the engine has no text yet. */
    var pending = ""
        private set

    /** Show that speech was detected, for engines that only give text at the end. */
    fun onSpeechStart() {
        if (pending.isEmpty()) pending = WAITING
    }

    /** Replace the unconfirmed words with a newer version. */
    fun onPartial(text: String) {
        pending = text
    }

    /** Move a finished piece into the confirmed text. */
    fun onFinal(text: String) {
        confirmed = "$confirmed $text".trim().takeLast(MAX_CHARS)
        pending = ""
    }

    /** Forget everything, ready for the next request. */
    fun reset() {
        confirmed = ""
        pending = ""
    }

    companion object {
        const val WAITING = "…"

        /** Several minutes of speech, so nonstop talking cannot grow the text forever. */
        const val MAX_CHARS = 8000
    }
}
