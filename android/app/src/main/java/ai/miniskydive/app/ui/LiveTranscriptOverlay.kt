package ai.miniskydive.app.ui

import ai.miniskydive.app.brain.LiveTranscript
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Panel at the top of the screen with everything heard so far, newest words always visible. It never takes focus, and
 * every touch goes through to the app below. Use from the main thread.
 */
class LiveTranscriptOverlay(private val context: Context) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private val transcript = LiveTranscript()
    private val maxPanelHeight = context.resources.displayMetrics.heightPixels / 2
    private val hide = Runnable {
        transcript.reset()
        panel.visibility = View.GONE
    }

    private val textView = TextView(context).apply {
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(dp(14), dp(10), dp(14), dp(10))
    }

    private val panel = object : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxPanelHeight, MeasureSpec.AT_MOST))

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            scrollTo(0, textView.height)
        }
    }.apply {
        visibility = View.GONE
        isVerticalScrollBarEnabled = false
        background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(Color.parseColor("#EE111827"))
            setStroke(dp(1), Color.parseColor("#10B981"))
        }
        addView(textView)
    }

    /** Window root. Hidden on its own during screenshots, so new words cannot make the panel reappear in one. */
    private val root = FrameLayout(context).apply { addView(panel) }

    /** Add the panel's window. Needs the "display over other apps" permission. */
    fun install() {
        val screenWidth = context.resources.displayMetrics.widthPixels
        val params = WindowManager.LayoutParams(
            minOf(dp(640), screenWidth - dp(24)),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(28)
            title = "MiniSkydive live transcript"
        }
        windowManager.addView(root, params)
    }

    /** Remove the window and forget the text. */
    fun remove() {
        handler.removeCallbacks(hide)
        if (root.isAttachedToWindow) windowManager.removeViewImmediate(root)
    }

    /** Hide or show the whole window, for screenshots. */
    fun setWindowVisible(visible: Boolean) {
        root.visibility = if (visible) View.VISIBLE else View.INVISIBLE
    }

    fun onSpeechStart() {
        transcript.onSpeechStart()
        render(SPEAKING_HIDE_MS)
    }

    fun onPartial(text: String) {
        transcript.onPartial(text)
        render(SPEAKING_HIDE_MS)
    }

    fun onFinal(text: String) {
        transcript.onFinal(text)
        render((DONE_HIDE_MS + transcript.confirmed.length * READ_MS_PER_CHAR).coerceAtMost(MAX_HIDE_MS))
    }

    /** Draw the current text and hide it after [hideAfterMs] without new words. */
    private fun render(hideAfterMs: Long) {
        val text = SpannableStringBuilder(transcript.confirmed)
        if (transcript.pending.isNotEmpty()) {
            if (text.isNotEmpty()) text.append(' ')
            text.append(transcript.pending, ForegroundColorSpan(Color.parseColor("#7DD3FC")), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        textView.text = text
        panel.visibility = View.VISIBLE
        handler.removeCallbacks(hide)
        handler.postDelayed(hide, hideAfterMs)
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    companion object {
        /** On-device speech gives no text for 8 s or more of nonstop talking, so wait longer than that. */
        private const val SPEAKING_HIDE_MS = 15_000L
        private const val DONE_HIDE_MS = 9_000L
        private const val READ_MS_PER_CHAR = 40L
        private const val MAX_HIDE_MS = 25_000L
    }
}
