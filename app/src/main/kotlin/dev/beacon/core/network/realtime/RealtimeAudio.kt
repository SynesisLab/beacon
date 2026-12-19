package dev.beacon.core.network.realtime

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * C1 · voice call audio I/O — the 24 kHz mic capture + speaker playback that
 * [RealtimeCallClient] rides. Split from the client so the protocol stays
 * Context-free + testable (the ViewModel wires the two, like VoiceInput/TtsPlayer).
 *
 * Capture: AudioRecord @24 kHz mono 16-bit (VOICE_COMMUNICATION source — it
 * enables acoustic echo cancellation so the mic never feeds the speaker back
 * into the call). Chunks of 960 samples (40 ms) ride
 * `input_audio_buffer.append` (realtime.py:134-137).
 *
 * Playback: a dedicated thread drains a queue into a streaming AudioTrack
 * (24 kHz mono). Barge-in (`speech_started`) flushes the queue + the track so
 * the assistant stops mid-sentence (web parity: realtime.ts:371 pauses the
 * worklet until the user's turn is confirmed).
 */
class RealtimeAudio(private val context: Context) {

    /** True when RECORD_AUDIO is granted (the call chip hides otherwise). */
    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    // ---- capture ------------------------------------------------------------

    private var recorder: AudioRecord? = null
    private var captureThread: Thread? = null

    /** Starts the mic capture thread; each 40 ms chunk rides [onPcm]. Returns
     *  an error string when the mic is unavailable (permission / init). */
    fun startCapture(onPcm: (ByteArray) -> Unit): String? {
        if (!hasPermission()) return "Microphone permission needed"
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, ENCODING)
        val audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            ENCODING,
            maxOf(minBuffer, CHUNK_BYTES * 2),
        )
        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            audioRecord.release()
            return "Microphone unavailable"
        }
        recorder = audioRecord
        audioRecord.startRecording()
        val thread = Thread {
            val buffer = ByteArray(CHUNK_BYTES)
            while (recorder === audioRecord) {
                val read = audioRecord.read(buffer, 0, buffer.size)
                if (read > 0) onPcm(buffer.copyOf(read))
            }
        }.also { it.start() }
        captureThread = thread
        return null
    }

    fun stopCapture() {
        val audioRec = recorder
        captureThread?.join(500)
        audioRec?.stop()
        audioRec?.release()
        recorder = null
        captureThread = null
    }

    // ---- playback -----------------------------------------------------------

    private var audioTrack: AudioTrack? = null
    private var playbackThread: Thread? = null
    private val playbackQueue = LinkedBlockingQueue<ByteArray>()

    /** Starts the speaker playback thread (idempotent). */
    fun startPlayback() {
        if (playbackThread != null) return
        val minBuffer = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, ENCODING)
        val track = AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
            AudioFormat.Builder()
                .setEncoding(ENCODING)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
            maxOf(minBuffer, CHUNK_BYTES * 2),
            AudioTrack.MODE_STREAM,
            0,
        )
        audioTrack = track
        track.play()
        val thread = Thread {
            while (audioTrack === track) {
                val chunk = playbackQueue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                audioTrack?.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING)
            }
        }.also { it.start() }
        playbackThread = thread
    }

    /** Queues one decoded PCM chunk for playback. */
    fun enqueuePlayback(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        playbackQueue.offer(pcm)
    }

    /** Barge-in: drop every queued chunk + flush the track so the assistant
     *  stops mid-sentence. The next `response.output_audio.delta` starts fresh. */
    fun flushPlayback() {
        playbackQueue.clear()
        audioTrack?.flush()
    }

    fun stopPlayback() {
        val thread = playbackThread
        playbackThread = null
        thread?.join(500)
        playbackQueue.clear()
        audioTrack?.stop()
        audioTrack?.release()
        audioTrack = null
    }

    fun release() {
        stopCapture()
        stopPlayback()
    }

    private companion object {
        const val SAMPLE_RATE = RealtimeCallClient.SAMPLE_RATE
        const val ENCODING = AudioFormat.ENCODING_PCM_16BIT

        /** 960 samples × 2 bytes = 40 ms at 24 kHz — the web worklet's capture
         *  quantum (realtime-audio.js:5 `Float32Array(960)`). */
        const val CHUNK_BYTES = 960 * 2
    }
}