package ai.miniskydive.app.brain

import android.content.Context
import android.content.SharedPreferences

private const val DEFAULT_LLM_BASE_URL = "https://openrouter.ai/api/v1"
private const val DEFAULT_LLM_MODEL = "openai/gpt-6.1-terra"
const val DEFAULT_ASSISTANT_NAME = "Gala"

data class AgentSettings(
    val llmBaseUrl: String = DEFAULT_LLM_BASE_URL,
    val llmModel: String = DEFAULT_LLM_MODEL,
    val llmApiKey: String = "",
    val asrMode: String = "local", // "local" (bundled offline SenseVoice) | "remote" (OpenAI-compatible ASR)
    val asrEndpoint: String = "https://api.siliconflow.cn/v1/audio/transcriptions",
    val asrModel: String = "FunAudioLLM/SenseVoiceSmall",
    val asrApiKey: String = "",
    val ttsEnabled: Boolean = true,
    val earlyActionOnPartial: Boolean = true,
    val maxSteps: Int = 24,
    val assistantName: String = DEFAULT_ASSISTANT_NAME,
    val liveModeEnabled: Boolean = false,
    val liveApiKey: String = "",
)

class AppPreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("miniskydive_prefs", Context.MODE_PRIVATE)

    /** Whether requests are saved to history. Takes effect right away, without "Save and start". */
    var isHistoryEnabled: Boolean
        get() = prefs.getBoolean("history_enabled", true)
        set(value) = prefs.edit().putBoolean("history_enabled", value).apply()

    /** Whether the control bar is locked in place. */
    var isBarPinned: Boolean
        get() = prefs.getBoolean("bar_pinned", false)
        set(value) = prefs.edit().putBoolean("bar_pinned", value).apply()

    /** Where the control bar was left: pixels from the center and from the bottom. Null until it is first moved. */
    var barPosition: Pair<Int, Int>?
        get() = if (prefs.contains("bar_y")) prefs.getInt("bar_x", 0) to prefs.getInt("bar_y", 0) else null
        set(value) {
            if (value == null) {
                prefs.edit().remove("bar_x").remove("bar_y").apply()
            } else {
                prefs.edit().putInt("bar_x", value.first).putInt("bar_y", value.second).apply()
            }
        }

    /** Reads all saved settings, with defaults for anything not set. */
    fun load(): AgentSettings = AgentSettings(
        llmBaseUrl = sanitizeAsciiField(prefs.getString("llm_base_url", DEFAULT_LLM_BASE_URL) ?: DEFAULT_LLM_BASE_URL),
        llmModel = sanitizeAsciiField(prefs.getString("llm_model", DEFAULT_LLM_MODEL) ?: DEFAULT_LLM_MODEL),
        llmApiKey = sanitizeAsciiField(prefs.getString("llm_api_key", "") ?: ""),
        asrMode = prefs.getString("asr_mode", "local") ?: "local",
        asrEndpoint = sanitizeAsciiField(
            prefs.getString("asr_endpoint", "https://api.siliconflow.cn/v1/audio/transcriptions")
                ?: "https://api.siliconflow.cn/v1/audio/transcriptions"
        ),
        asrModel = sanitizeAsciiField(prefs.getString("asr_model", "FunAudioLLM/SenseVoiceSmall") ?: "FunAudioLLM/SenseVoiceSmall"),
        asrApiKey = sanitizeAsciiField(prefs.getString("asr_api_key", "") ?: ""),
        ttsEnabled = prefs.getBoolean("tts_enabled", true),
        earlyActionOnPartial = prefs.getBoolean("early_action_on_partial", true),
        maxSteps = prefs.getInt("max_steps", 24),
        assistantName = cleanAssistantName(prefs.getString("assistant_name", "") ?: ""),
        liveModeEnabled = prefs.getBoolean("live_mode_enabled", false),
        liveApiKey = sanitizeAsciiField(prefs.getString("live_api_key", "") ?: ""),
    )

    /** Saves all settings. */
    fun save(s: AgentSettings) {
        prefs.edit()
            .putString("llm_base_url", sanitizeAsciiField(s.llmBaseUrl).trimEnd('/'))
            .putString("llm_model", sanitizeAsciiField(s.llmModel))
            .putString("llm_api_key", sanitizeAsciiField(s.llmApiKey))
            .putString("asr_mode", s.asrMode.trim())
            .putString("asr_endpoint", sanitizeAsciiField(s.asrEndpoint))
            .putString("asr_model", sanitizeAsciiField(s.asrModel))
            .putString("asr_api_key", sanitizeAsciiField(s.asrApiKey))
            .putBoolean("tts_enabled", s.ttsEnabled)
            .putBoolean("early_action_on_partial", s.earlyActionOnPartial)
            .putInt("max_steps", s.maxSteps.coerceIn(2, 48))
            .putString("assistant_name", cleanAssistantName(s.assistantName))
            .putBoolean("live_mode_enabled", s.liveModeEnabled)
            .putString("live_api_key", sanitizeAsciiField(s.liveApiKey))
            .apply()
    }

    companion object {
        private val UNICODE_DASHES = Regex("[\\u2010-\\u2015\\u2212\\uFE58\\uFE63\\uFF0D]")
        private val NON_VISIBLE_ASCII = Regex("[^\\x21-\\x7E]+")
        private const val MAX_NAME_LENGTH = 30

        /** One short line, because the name goes into the model prompt. Blank gives the default name. */
        fun cleanAssistantName(raw: String): String =
            raw.replace(Regex("[\\s\\p{Cntrl}]+"), " ").trim().take(MAX_NAME_LENGTH).trim().ifEmpty { DEFAULT_ASSISTANT_NAME }

        /** Convert Chinese/mobile IME smart dashes (`–`, `—`, `－`) to ASCII `-` and strip non-ASCII/invisible chars. */
        fun sanitizeAsciiField(raw: String): String =
            raw.replace(UNICODE_DASHES, "-")
                .replace('：', ':')
                .replace('／', '/')
                .replace(NON_VISIBLE_ASCII, "")
    }
}
