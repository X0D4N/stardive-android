package com.stardive.android.app

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Keeps the microphone open for a session and delivers its audio as 16 kHz mono PCM16. Ported
 * from `App/MicCapture.swift`; Android records at 16 kHz directly, so the iOS resampler
 * ([com.stardive.android.speech]'s PCM16Converter) has nothing to do here.
 */
class MicCapture {
    /** Called on a worker thread with each chunk of 16-bit little-endian PCM. */
    var onAudio: ((ByteArray) -> Unit)? = null

    private var record: AudioRecord? = null
    private var job: Job? = null
    private val lock = Any()
    private var buffers = 0
    private var latestLevel = 0f

    /** Audio buffers received since start, and the level of the latest one (0 to 1). */
    val stats: Pair<Int, Float>
        get() = synchronized(lock) { buffers to latestLevel }

    @SuppressLint("MissingPermission")
    fun start(scope: CoroutineScope) {
        if (record != null) return
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val size = maxOf(minimum, SAMPLE_RATE / 5 * 2)
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            size,
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            throw IllegalStateException("the microphone could not be opened")
        }
        recorder.startRecording()
        record = recorder
        job = scope.launch(Dispatchers.IO) {
            val buffer = ByteArray(size)
            while (true) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read <= 0) continue
                var sum = 0.0
                var index = 0
                while (index + 1 < read) {
                    val sample = (buffer[index].toInt() and 0xFF) or (buffer[index + 1].toInt() shl 8)
                    val value = sample.toShort() / 32768.0
                    sum += value * value
                    index += 2
                }
                val samples = maxOf(1, read / 2)
                val level = minOf(1.0, Math.sqrt(sum / samples) * 8).toFloat()
                synchronized(lock) {
                    buffers += 1
                    latestLevel = level
                }
                onAudio?.invoke(buffer.copyOf(read))
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        record?.let {
            try {
                it.stop()
            } catch (ignored: IllegalStateException) {
                // Already stopped.
            }
            it.release()
        }
        record = null
        onAudio = null
        synchronized(lock) {
            buffers = 0
            latestLevel = 0f
        }
    }

    companion object {
        /** The sample rate of the audio handed to [onAudio]. */
        const val OUTPUT_SAMPLE_RATE = 16_000
        private const val SAMPLE_RATE = OUTPUT_SAMPLE_RATE
    }
}
