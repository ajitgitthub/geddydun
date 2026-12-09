package com.personal.remindme

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.io.File
import java.io.OutputStream

/**
 * Writes down a saved voice note with the phone's own speech-to-text: free, no key, on the phone.
 * The recording is decoded to raw sound and fed to the recognizer (Android 13+), in pieces at each pause.
 */
object PhoneStt {
    fun available(ctx: Context): Boolean =
        Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isRecognitionAvailable(ctx)

    /** Call on the main thread. [done] runs on the main thread: the text, or null with a reason. */
    fun run(ctx: Context, f: File, durMs: Long, done: (String?, String?) -> Unit) {
        if (Build.VERSION.SDK_INT < 33) return done(null, "Needs Android 13")
        val main = Handler(Looper.getMainLooper())
        val (rate, channels) = runCatching {
            val ex = MediaExtractor().apply { setDataSource(f.path) }
            val fmt = ex.getTrackFormat(0)
            ex.release()
            fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) to fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        }.getOrElse { return done(null, "Couldn't open the recording") }

        val sr = runCatching {
            if (SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)) SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
            else SpeechRecognizer.createSpeechRecognizer(ctx)
        }.getOrElse { return done(null, "Phone speech-to-text isn't available") }
        val (read, write) = ParcelFileDescriptor.createPipe().let { it[0] to it[1] }
        val parts = mutableListOf<String>()
        var finished = false

        fun finish(why: String?) {
            if (finished) return
            finished = true
            runCatching { sr.destroy() }
            runCatching { read.close() }
            val t = parts.joinToString(" ").replace(Regex("\\s+"), " ").trim()
            if (t.isNotBlank()) done(t.replaceFirstChar { it.uppercase() }, null) else done(null, why ?: "Couldn't hear any words")
        }

        fun first(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()

        sr.setRecognitionListener(object : RecognitionListener {
            override fun onSegmentResults(b: Bundle) { first(b).takeIf { it.isNotEmpty() }?.let { parts += it } }
            override fun onEndOfSegmentedSession() = finish(null)
            override fun onResults(b: Bundle?) {
                first(b).takeIf { it.isNotEmpty() }?.let { parts += it }
                finish(null)
            }
            override fun onError(e: Int) = finish(
                when (e) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> null
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                        "English speech isn't downloaded on this phone"
                    else -> "Phone speech-to-text failed ($e)"
                },
            )
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(b: Bundle?) {}
            override fun onEvent(t: Int, b: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, read)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, rate)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, channels)
            putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
        }
        runCatching { sr.startListening(intent) }.onFailure { finish("Phone speech-to-text didn't start"); return }

        Thread {
            runCatching { ParcelFileDescriptor.AutoCloseOutputStream(write).use { decode(f, it) } }
        }.start()
        // Safety net: never leave it "writing it down" forever.
        main.postDelayed({ finish("Phone speech-to-text took too long") }, durMs + 45_000)
    }

    /** Decodes the AAC recording to 16-bit PCM and writes it out. */
    private fun decode(f: File, out: OutputStream) {
        val ex = MediaExtractor().apply { setDataSource(f.path); selectTrack(0) }
        val fmt = ex.getTrackFormat(0)
        val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        try {
            codec.configure(fmt, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var inDone = false
            while (true) {
                if (!inDone) {
                    val ii = codec.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val n = ex.readSampleData(codec.getInputBuffer(ii)!!, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true
                        } else {
                            codec.queueInputBuffer(ii, 0, n, ex.sampleTime, 0); ex.advance()
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10_000)
                if (oi >= 0) {
                    if (info.size > 0) {
                        val b = codec.getOutputBuffer(oi)!!
                        val arr = ByteArray(info.size)
                        b.position(info.offset); b.get(arr)
                        out.write(arr)
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
            ex.release()
        }
    }
}
