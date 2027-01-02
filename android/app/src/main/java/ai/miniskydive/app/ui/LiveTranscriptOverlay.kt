package ai.miniskydive.app.ui

import ai.miniskydive.app.brain.LiveTranscript
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Panel next to the control bar with everything heard so far, newest words always visible. It never takes focus, and
 * every touch goes through to the app below. Use from the main thread.
 */
class LiveTranscriptOverlay(private val context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private val transcript = LiveTranscript()
    private var maxPanelHeight = context.resources.displayMetrics.heightPixels / 2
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

    /**
     * Put the panel on top of [ink] in one view, for a single window. Android drops taps that pass through two
     * see-through windows of the same app, because their opacities add up.
     */
    fun wrap(ink: View): View = FrameLayout(context).apply {
        addView(ink)
        val width = minOf(dp(640), context.resources.displayMetrics.widthPixels - dp(24))
        val params = FrameLayout.LayoutParams(
            width,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        )
        addView(panel, params)
    }

    /**
     * Put the panel right above the control bar, or below it when the bar is in the top third of the screen. All values
     * are pixels inside the wrapped view. [barOffsetX] is how far the bar is from the horizontal center.
     */
    fun placeNextTo(barTop: Int, barBottom: Int, barOffsetX: Int) {
        val layer = panel.parent as? View ?: return
        val params = panel.layoutParams as FrameLayout.LayoutParams
        val isAbove = barTop > layer.height / 3
        val space = if (isAbove) barTop else layer.height - barBottom
        maxPanelHeight = (space - dp(GAP_DP) * 2).coerceIn(dp(40), maxOf(dp(40), layer.height / 2))
        params.gravity = Gravity.CENTER_HORIZONTAL or if (isAbove) Gravity.BOTTOM else Gravity.TOP
        params.bottomMargin = if (isAbove) layer.height - barTop + dp(GAP_DP) else 0
        params.topMargin = if (isAbove) 0 else barBottom + dp(GAP_DP)
        val maxOffset = ((layer.width - params.width) / 2).coerceAtLeast(0)
        panel.translationX = barOffsetX.coerceIn(-maxOffset, maxOffset).toFloat()
        panel.layoutParams = params
    }

    /** Stop the hide timer. The window belongs to the caller. */
    fun release() = handler.removeCallbacks(hide)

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
        private const val GAP_DP = 8

        /** On-device speech gives no text for 8 s or more of nonstop talking, so wait longer than that. */
        private const val SPEAKING_HIDE_MS = 15_000L
        private const val DONE_HIDE_MS = 9_000L
        private const val READ_MS_PER_CHAR = 40L
        private const val MAX_HIDE_MS = 25_000L
    }
}
