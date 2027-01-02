package ai.miniskydive.app.ui

import ai.miniskydive.app.brain.AppPreferences
import ai.miniskydive.app.brain.TranscriptHistory
import android.graphics.Color
import android.os.Bundle
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat

/** Lists saved requests, newest first, with the on/off switch and Clear. */
class HistoryActivity : AppCompatActivity() {

    private val history by lazy { TranscriptHistory.get(this) }
    private lateinit var adapter: ArrayAdapter<TranscriptHistory.Item>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BACKGROUND
        setContentView(buildLayout())
    }

    override fun onStart() {
        super.onStart()
        history.onChange = { runOnUiThread(::refresh) }
        refresh()
    }

    override fun onStop() {
        history.onChange = null
        super.onStop()
    }

    private fun refresh() {
        adapter.clear()
        adapter.addAll(history.items().asReversed())
    }

    private fun buildLayout(): View {
        val prefs = AppPreferences(this)
        val toggle = SwitchCompat(this).apply {
            text = "Save history"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            switchPadding = dp(10)
            isChecked = prefs.isHistoryEnabled
            setOnCheckedChangeListener { _, isChecked -> prefs.isHistoryEnabled = isChecked }
        }
        val clear = Button(this).apply {
            text = "Clear"
            setOnClickListener { confirmClear() }
        }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(toggle)
            addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            addView(clear)
        }
        val note = label("Kept only on this device, last ${TranscriptHistory.MAX_ENTRIES} requests. Nothing is saved while a password field is selected, or for a short time after.", 12f, "#94A3B8")
        val empty = label("Nothing saved yet", 14f, "#94A3B8").apply { setPadding(0, dp(24), 0, 0) }

        adapter = object : ArrayAdapter<TranscriptHistory.Item>(this, 0) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                buildRow(getItem(position)!!)
        }
        val list = ListView(this).apply {
            adapter = this@HistoryActivity.adapter
            emptyView = empty
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BACKGROUND)
            setPadding(dp(18), dp(18), dp(18), 0)
            addView(header)
            addView(note)
            addView(empty)
            addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    /** Show the time, what was heard and what the app did. */
    private fun buildRow(item: TranscriptHistory.Item): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(12), 0, dp(12))
        val flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_ALL
        addView(label(DateUtils.formatDateTime(context, item.timeMs, flags), 12f, "#38BDF8"))
        addView(label(item.heard, 15f, "#FFFFFF"))
        val actions = item.actions.ifEmpty { listOf("No action taken") }
        addView(label(actions.joinToString("\n") { "• $it" }, 13f, "#CBD5E1"))
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setMessage("Delete all saved history?")
            .setPositiveButton("Clear") { _, _ -> history.clear() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun label(content: String, sizeSp: Float, color: String): TextView = TextView(this).apply {
        text = content
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(Color.parseColor(color))
        setPadding(0, dp(2), 0, dp(2))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private val BACKGROUND = Color.parseColor("#0B0F19")
    }
}
