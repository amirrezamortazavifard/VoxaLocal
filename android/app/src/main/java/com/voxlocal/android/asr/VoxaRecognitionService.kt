package com.voxlocal.android.asr

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.voxlocal.android.util.PersianTypography
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

class VoxaRecognitionService : RecognitionService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private var worker: Thread? = null

    override fun onStartListening(recognizerIntent: Intent?, listener: Callback) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            listener.error(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
            return
        }
        if (!running.compareAndSet(false, true)) {
            listener.error(SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
            return
        }

        val langExtra = recognizerIntent?.getStringExtra("android.speech.extra.LANGUAGE").orEmpty()
        val langs = when {
            langExtra.startsWith("en", ignoreCase = true) -> "en"
            else -> "fa,en"
        }

        worker = Thread {
            runSession(langs, listener)
        }.apply { start() }
    }

    private fun runSession(langs: String, listener: Callback) {
        val session = AsrEngine.startSession(this, langs, 1)
        if (session == 0L) {
            running.set(false)
            mainHandler.post { listener.error(SpeechRecognizer.ERROR_CLIENT) }
            return
        }

        val minBuf = AudioRecord.getMinBufferSize(
            AsrEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            AsrEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )

        val committed = StringBuilder()
        try {
            recorder.startRecording()
            mainHandler.post { listener.readyForSpeech(Bundle()) }

            val shortBuf = ShortArray(1600)
            val floatBuf = FloatArray(1600)
            while (running.get()) {
                val read = recorder.read(shortBuf, 0, shortBuf.size)
                if (read <= 0) continue
                var sumSq = 0.0
                for (i in 0 until read) {
                    val v = shortBuf[i] / 32768f
                    floatBuf[i] = v
                    sumSq += v * v
                }
                val rms = sqrt(sumSq / read).toFloat()
                mainHandler.post { listener.rmsChanged(rms * 10f) }

                val slice = if (read == floatBuf.size) floatBuf else floatBuf.copyOf(read)
                val json = JSONObject(AsrEngine.pushAudio(session, slice))
                val c = json.optString("commit")
                val p = json.optString("partial")
                if (c.isNotEmpty()) {
                    if (committed.isNotEmpty()) committed.append(' ')
                    committed.append(c)
                }
                val live = PersianTypography.normalize(
                    listOf(committed.toString(), p).filter { it.isNotBlank() }.joinToString(" ")
                )
                if (live.isNotEmpty()) {
                    val b = Bundle().apply {
                        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(live))
                    }
                    mainHandler.post { listener.partialResults(b) }
                }
            }

            val endJson = JSONObject(AsrEngine.finishSession(session))
            val tail = endJson.optString("commit")
            if (tail.isNotEmpty()) {
                if (committed.isNotEmpty()) committed.append(' ')
                committed.append(tail)
            }
            val finalStr = PersianTypography.normalize(committed.toString())
            val resultBundle = Bundle().apply {
                putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(finalStr))
            }
            mainHandler.post { listener.results(resultBundle) }
        } catch (_: Exception) {
            mainHandler.post { listener.error(SpeechRecognizer.ERROR_AUDIO) }
        } finally {
            running.set(false)
            runCatching { recorder.stop() }
            recorder.release()
            AsrEngine.freeSession(session)
        }
    }

    override fun onStopListening(listener: Callback) {
        running.set(false)
    }

    override fun onCancel(listener: Callback) {
        running.set(false)
    }
}
