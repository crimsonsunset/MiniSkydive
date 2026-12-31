package ai.miniskydive.app.brain

import android.content.Context
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File

/**
 * Requests the app heard and what it did about each one, newest last. Kept in one file on this device.
 *
 * ponytail: every change rewrites the whole file on the calling thread. The limits keep that small. Move to a
 * database if the limits grow.
 */
class TranscriptHistory(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val isEnabled: () -> Boolean,
) {
    /** One request. [actions] is only changed through [addAction]. */
    class Entry internal constructor(val timeMs: Long, val heard: String, internal val actions: MutableList<String>)

    /** Read-only copy of an [Entry] for display. */
    data class Item(val timeMs: Long, val heard: String, val actions: List<String>)

    private val entries: MutableList<Entry> = read()

    /** Called after every change, on the thread that made it. */
    @Volatile
    var onChange: (() -> Unit)? = null

    /** Save a new request. Returns null when history is off. */
    fun begin(heard: String): Entry? {
        val entry = synchronized(this) {
            if (!isEnabled()) return null
            Entry(clock(), heard.take(MAX_TEXT), mutableListOf()).also {
                entries.add(it)
                while (entries.size > MAX_ENTRIES) entries.removeAt(0)
                write()
            }
        }
        onChange?.invoke()
        return entry
    }

    /** Add what the app did to [entry]. Ignored when history is off, or the entry was cleared or never saved. */
    fun addAction(entry: Entry?, action: String) {
        synchronized(this) {
            if (entry == null || !isEnabled() || entry !in entries || entry.actions.size >= MAX_ACTIONS) return
            entry.actions.add(action.take(MAX_TEXT))
            write()
        }
        onChange?.invoke()
    }

    /** Remove every entry from memory and disk. */
    fun clear() {
        synchronized(this) {
            entries.clear()
            write()
        }
        onChange?.invoke()
    }

    /** Copy of all entries, oldest first. */
    @Synchronized
    fun items(): List<Item> = entries.map { Item(it.timeMs, it.heard, it.actions.toList()) }

    private fun write() {
        val json = JSONArray()
        entries.forEach {
            json.put(JSONObject().put("time", it.timeMs).put("heard", it.heard).put("actions", JSONArray(it.actions)))
        }
        val temp = File(file.path + ".tmp")
        temp.writeText(json.toString())
        temp.renameTo(file)
    }

    private fun read(): MutableList<Entry> {
        if (!file.exists()) return mutableListOf()
        return try {
            val json = JSONArray(file.readText())
            (0 until json.length()).mapTo(mutableListOf()) { index ->
                val item = json.getJSONObject(index)
                val actions = item.getJSONArray("actions")
                Entry(item.getLong("time"), item.getString("heard"), MutableList(actions.length()) { actions.getString(it) })
            }
        } catch (_: JSONException) {
            mutableListOf()
        }
    }

    companion object {
        const val MAX_ENTRIES = 200
        const val MAX_ACTIONS = 100
        const val MAX_TEXT = 4000

        @Volatile
        private var shared: TranscriptHistory? = null

        /** The app-wide history. Stored where Android backup does not copy it, so it stays on the device. */
        fun get(context: Context): TranscriptHistory = shared ?: synchronized(this) {
            shared ?: run {
                val prefs = AppPreferences(context)
                TranscriptHistory(File(context.applicationContext.noBackupFilesDir, "history.json")) { prefs.isHistoryEnabled }
                    .also { shared = it }
            }
        }

        /** Describe a command in plain words. [hideText] leaves out text typed into a password field. */
        fun describe(cmd: ActionCommand, hideText: Boolean = false): String = when (cmd.verb) {
            "open_app" -> "Opened ${cmd.text}"
            "open_url" -> "Opened ${cmd.text}"
            "type" -> if (hideText) "Typed hidden text" else "Typed \"${cmd.text}\""
            "press" -> "Pressed ${cmd.keys.joinToString(" + ")}"
            "click" -> "Tapped at ${cmd.x.toInt()}, ${cmd.y.toInt()}"
            "double_click" -> "Double-tapped at ${cmd.x.toInt()}, ${cmd.y.toInt()}"
            "right_click" -> "Long-pressed at ${cmd.x.toInt()}, ${cmd.y.toInt()}"
            "drag" -> "Dragged from ${cmd.x.toInt()}, ${cmd.y.toInt()} to ${cmd.x2.toInt()}, ${cmd.y2.toInt()}"
            "scroll" -> "Scrolled ${if (cmd.dy < 0) "down" else if (cmd.dy > 0) "up" else "sideways"}"
            "clear" -> "Cleared the drawings"
            else -> if (cmd.isOverlay) "Drew on the screen" else cmd.raw
        }
    }
}
