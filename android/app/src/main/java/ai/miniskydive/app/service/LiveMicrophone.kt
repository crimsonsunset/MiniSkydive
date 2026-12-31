package ai.miniskydive.app.service

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.PowerManager
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Listens to the device mic and hands over audio only while someone is talking. Speech is detected on the device, so
 * silence and background noise never leave it.
 */
class LiveMicrophone(
    context: Context,
    private val isReplyPlaying: () -> Boolean,
    private val onSpeechStart: (preRoll: ByteArray) -> Unit,
    private val onSpeechAudio: (pcm16le: ByteArray) -> Unit,
    private val onSpeechEnd: () -> Unit,
    private val onError: (String) -> Unit,
) {
    private val appContext = context.applicationContext
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var captureJob: Job? = null

    fun start() {
        if (captureJob?.isActive == true) return
        captureJob = scope.launch {
            val vad = try {
                createVad()
            } catch (e: Throwable) {
                onError("Could not start speech detection: ${e.message ?: "unknown"}")
                return@launch
            }
            try {
                // Another app can take the mic away, so keep reopening it while live mode is on.
                while (isActive) {
                    try {
                        captureUntilLost(vad)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        onError("Microphone problem: ${e.message ?: "unknown"}")
                    }
                    delay(REOPEN_DELAY_MS)
                }
            } finally {
                vad.release()
            }
        }
    }

    fun stop() {
        captureJob?.cancel()
        captureJob = null
    }

    fun release() {
        stop()
        scope.cancel()
    }

    private fun createVad(): Vad {
        val silero = SileroVadModelConfig().apply {
            model = "models/silero_vad.onnx"
            threshold = 0.58f
            minSilenceDuration = 0.40f
            minSpeechDuration = 0.18f
            windowSize = WINDOW
        }
        val config = VadModelConfig().apply {
            sileroVadModelConfig = silero
            sampleRate = SAMPLE_RATE
            numThreads = 1
            provider = "cpu"
        }
        return Vad(appContext.assets, config)
    }

    /** Read the mic until it fails, is silenced by the system, or live mode stops. */
    @SuppressLint("MissingPermission")
    private suspend fun captureUntilLost(vad: Vad) {
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            SAMPLE_RATE * 2,
        )
        var echoCanceler: AcousticEchoCanceler? = null
        var isSpeaking = false
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw IOException("could not open the microphone")
            echoCanceler = runCatching { AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true } }.getOrNull()
            recorder.startRecording()
            vad.reset()

            val window = ShortArray(WINDOW)
            val samples = FloatArray(WINDOW)
            val preRoll = ArrayDeque<ByteArray>()
            var voicedWindows = 0
            var spokenWindows = 0
            var silentWindows = 0

            while (kotlin.coroutines.coroutineContext.isActive && silentWindows < MAX_SILENCED_WINDOWS) {
                if (recorder.read(window, 0, WINDOW) < WINDOW) throw IOException("the microphone stopped")
                var sumSquares = 0.0
                for (i in 0 until WINDOW) {
                    samples[i] = window[i] / 32768f
                    sumSquares += (samples[i] * samples[i]).toDouble()
                }
                // The system feeds exact zeros when another app takes over the mic.
                silentWindows = if (sumSquares == 0.0) silentWindows + 1 else 0

                vad.acceptWaveform(samples)
                while (!vad.empty()) vad.pop()
                val hearsSpeech = vad.isSpeechDetected() && powerManager.isInteractive
                val pcm = VoiceInputController.floatsToPcm16Le(samples)

                if (isSpeaking) {
                    onSpeechAudio(pcm)
                    spokenWindows++
                    if (!hearsSpeech || spokenWindows >= MAX_SPOKEN_WINDOWS) {
                        isSpeaking = false
                        voicedWindows = 0
                        vad.reset()
                        onSpeechEnd()
                    }
                    continue
                }

                preRoll.addLast(pcm)
                if (preRoll.size > PRE_ROLL_WINDOWS) preRoll.removeFirst()
                val hasCompetingSound = isReplyPlaying() || audioManager.isMusicActive
                val minLoudness = if (hasCompetingSound) -30.0 else -44.0
                val isLoudEnough = VoiceInputController.rmsDbfsFromMeanSq(sumSquares / WINDOW) >= minLoudness
                if (!hearsSpeech) voicedWindows = 0 else if (isLoudEnough) voicedWindows++
                if (voicedWindows >= if (hasCompetingSound) 7 else 2) {
                    isSpeaking = true
                    spokenWindows = 0
                    onSpeechStart(ByteArrayOutputStream().apply { preRoll.forEach { write(it) } }.toByteArray())
                    preRoll.clear()
                }
            }
        } finally {
            if (isSpeaking) onSpeechEnd()
            echoCanceler?.release()
            runCatching { recorder.stop() }
            recorder.release()
        }
    }

    private companion object {
        const val SAMPLE_RATE = 16000
        const val WINDOW = 512 // 32 ms
        const val PRE_ROLL_WINDOWS = 20 // 640 ms, so the first word is not cut off
        const val MAX_SPOKEN_WINDOWS = 625 // 20 s, so a nearby TV cannot stream forever
        const val MAX_SILENCED_WINDOWS = 120
        const val REOPEN_DELAY_MS = 500L
    }
}
