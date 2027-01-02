package ai.miniskydive.app.service

import ai.miniskydive.app.brain.AppPreferences
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.FileNotFoundException
import java.util.concurrent.Executors

/**
 * Setup and test access for `adb shell content read|write`. The manifest guards it with `android.permission.DUMP`,
 * which the adb shell holds and normal apps cannot request. Data travels over stdin so keys never reach argv or logs.
 *
 * - write `settings`: JSON with any of `base_url`, `model`, `api_key`, `name`, `tts`, `window_capture`
 * - write `command`: the text to run, or nothing to only start the companion. `?fresh=1` clears the conversation first
 * - write `drag`: `x1 y1 x2 y2` in display pixels, sent as an app gesture. The result goes to logcat
 * - read `trace`: timing of the latest task as JSON
 */
class AdbControlProvider : ContentProvider() {
    private val worker = Executors.newSingleThreadExecutor()

    override fun onCreate(): Boolean = true

    /** Connect the caller to a pipe and handle its data in call order on one worker thread. */
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val isWrite = mode.startsWith("w")
        val handler: (String) -> Unit = when (uri.lastPathSegment) {
            "settings" -> ::applySettings
            "command" -> { text -> runCommand(text, uri.getQueryParameter("fresh") == "1") }
            "drag" -> ::runDrag
            "trace" -> { _ -> }
            else -> throw FileNotFoundException("Unknown path")
        }
        if (isWrite == (uri.lastPathSegment == "trace")) throw FileNotFoundException("Wrong mode for this path")

        val (readEnd, writeEnd) = ParcelFileDescriptor.createReliablePipe()
        worker.execute {
            try {
                if (isWrite) {
                    handler(ParcelFileDescriptor.AutoCloseInputStream(readEnd).bufferedReader().use { it.readText() }.trim())
                } else {
                    ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use {
                        it.write(FloatingCompanionService.trace.toJson().toByteArray())
                    }
                }
            } catch (e: Exception) {
                Log.w("MiniSkydive", "adb ${uri.lastPathSegment} failed: ${e.javaClass.simpleName}")
            }
        }
        return if (isWrite) writeEnd else readEnd
    }

    /** Merge the given JSON fields into the saved settings. */
    private fun applySettings(json: String) {
        val fields = JSONObject(json)
        val prefs = AppPreferences(context!!)
        val current = prefs.load()
        prefs.save(
            current.copy(
                llmBaseUrl = fields.optString("base_url", current.llmBaseUrl),
                llmModel = fields.optString("model", current.llmModel),
                llmApiKey = fields.optString("api_key", current.llmApiKey),
                ttsEnabled = fields.optBoolean("tts", current.ttsEnabled),
                assistantName = fields.optString("name", current.assistantName),
            )
        )
        if (fields.has("window_capture")) {
            MiniSkydiveAccessibilityService.forceWindowCapture = fields.getBoolean("window_capture")
        }
    }

    /** Send one raw drag and log whether Android completed it. */
    private fun runDrag(text: String) {
        val (x1, y1, x2, y2) = text.split(Regex("\\s+")).map { it.toFloat() }
        val completed = runBlocking { MiniSkydiveAccessibilityService.activeInstance?.dragOnDisplay(x1, y1, x2, y2) }
        Log.i("MiniSkydive", "adb drag $text completed=$completed")
    }

    /** Start the companion if needed and hand it a typed command. */
    private fun runCommand(text: String, fresh: Boolean) {
        val intent = Intent(context, FloatingCompanionService::class.java)
            .setAction(FloatingCompanionService.ACTION_RUN_COMMAND)
            .putExtra(FloatingCompanionService.EXTRA_TEXT, text)
            .putExtra(FloatingCompanionService.EXTRA_FRESH, fresh)
        ContextCompat.startForegroundService(context!!, intent)
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?): Int = 0
}
