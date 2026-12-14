package com.example.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

private const val TAG = "VoiceAudioPipeline"
private const val INPUT_SAMPLE_RATE_HZ = 16_000
private const val INPUT_FRAME_SAMPLES = 320 // 20ms at 16 kHz
private const val OUTPUT_SAMPLE_RATE_HZ = 24_000

private data class PcmOutputChunk(
    val epoch: Long,
    val pcmBytes: ByteArray,
)

/**
 * Full-duplex Android audio pipeline built for the Gemini Live API.
 *
 * - Captures 16 kHz 16-bit mono PCM via [AudioRecord] with hardware
 *   [AcousticEchoCanceler] and [NoiseSuppressor] when available.
 * - Streams Gemini Live's native 24 kHz 16-bit mono PCM audio output through a
 *   low-latency [AudioTrack] without blocking the WebSocket receiver thread.
 * - Runs continuous low-latency VAD for highest-priority barge-in: the moment
 *   the user begins speaking while Gemini is talking, [AudioTrack] is paused and
 *   flushed immediately and [onBargeInDetected] fires.
 */
class VoiceAudioPipeline(
    private val context: Context,
    private val onAudioFrame: (pcm16k: ByteArray, normalizedLevel: Float) -> Unit,
    private val onBargeInDetected: () -> Unit,
    private val onPlaybackStateChanged: (isSpeaking: Boolean) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val audioManager: AudioManager by lazy {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _micAmplitude = MutableStateFlow(0f)
    val micAmplitude: StateFlow<Float> = _micAmplitude.asStateFlow()

    private val _speechAmplitude = MutableStateFlow(0f)
    val speechAmplitude: StateFlow<Float> = _speechAmplitude.asStateFlow()

    private val isMuted = AtomicBoolean(false)
    private val audioOutputEnabled = AtomicBoolean(true)
    private val sensitivityRef = AtomicReference(0.60f)
    private val playbackEpoch = AtomicLong(0L)
    private val lastAudioPlayTimestampMs = AtomicLong(0L)

    private val outputChannel = Channel<PcmOutputChunk>(capacity = Channel.UNLIMITED)

    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var recordJob: Job? = null

    private var audioTrack: AudioTrack? = null
    private var playbackJob: Job? = null
    private var playbackIdleWatcherJob: Job? = null
    private var focusRequest: AudioFocusRequest? = null
    private val recordLock = Any()
    private val trackLock = Any()
    private val playbackConsumerStarted = AtomicBoolean(false)

    fun updateBargeInSensitivity(sensitivity: Float) {
        sensitivityRef.set(sensitivity.coerceIn(0.15f, 0.95f))
    }

    fun setMuted(muted: Boolean) {
        isMuted.set(muted)
        if (muted) {
            _micAmplitude.value = 0f
        }
    }

    fun setAudioOutputEnabled(enabled: Boolean) {
        audioOutputEnabled.set(enabled)
        if (!enabled) {
            interruptPlaybackImmediately()
        }
    }

    fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Starts continuous 16 kHz PCM capture for real-time Gemini Live uplink and barge-in VAD.
     */
    fun startListening(): Boolean {
        if (_isListening.value) return true
        if (!hasRecordAudioPermission()) {
            Log.w(TAG, "Cannot start AudioRecord: RECORD_AUDIO not granted")
            return false
        }

        val minBuf = AudioRecord.getMinBufferSize(
            INPUT_SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf == AudioRecord.ERROR || minBuf == AudioRecord.ERROR_BAD_VALUE) {
            Log.e(TAG, "Invalid AudioRecord buffer size: $minBuf")
            return false
        }

        val bufferSize = maxOf(minBuf * 2, INPUT_FRAME_SAMPLES * 2 * 4)
        return try {
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                INPUT_SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                return false
            }

            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply {
                    enabled = true
                }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(recorder.audioSessionId)?.apply {
                    enabled = true
                }
            }

            synchronized(recordLock) {
                recorder.startRecording()
                audioRecord = recorder
                _isListening.value = true
            }

            recordJob?.cancel()
            recordJob = scope.launch(Dispatchers.IO) {
                runCaptureLoop(recorder)
            }
            true
        } catch (se: SecurityException) {
            Log.e(TAG, "SecurityException starting AudioRecord", se)
            false
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start AudioRecord", e)
            false
        }
    }

    private suspend fun runCaptureLoop(recorder: AudioRecord) {
        val shortBuffer = ShortArray(INPUT_FRAME_SAMPLES)
        val byteBuffer = ByteArray(INPUT_FRAME_SAMPLES * 2)

        var consecutiveBargeInFrames = 0
        var lastBargeInTimestampMs = 0L

        try {
            while (scope.isActive && _isListening.value) {
                val readCount = try {
                    recorder.read(shortBuffer, 0, shortBuffer.size)
                } catch (e: Exception) {
                    Log.w(TAG, "AudioRecord read interrupted", e)
                    break
                }

            if (readCount <= 0) {
                delay(10)
                continue
            }

            if (isMuted.get()) {
                _micAmplitude.value = 0f
                consecutiveBargeInFrames = 0
                continue
            }

            var sumSquares = 0.0
            for (i in 0 until readCount) {
                val sample = shortBuffer[i].toInt()
                sumSquares += sample * sample
                byteBuffer[i * 2] = (sample and 0xFF).toByte()
                byteBuffer[i * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
            }

            val rms = sqrt(sumSquares / readCount).toFloat()
            val normalizedLevel = (rms / 6000f).coerceIn(0f, 1f)
            _micAmplitude.value = normalizedLevel

            val frameBytes = if (readCount == INPUT_FRAME_SAMPLES) {
                byteBuffer.copyOf()
            } else {
                byteBuffer.copyOf(readCount * 2)
            }

            // Stream every live 16kHz PCM frame directly to Gemini Live.
            onAudioFrame(frameBytes, normalizedLevel)

            // HIGHEST PRIORITY LOCAL BARGE-IN: stop outgoing Gemini playback immediately
            // if user voice rises above dynamic threshold while assistant is speaking.
            val sensitivity = sensitivityRef.get()
            val bargeInThreshold = (0.38f - sensitivity * 0.28f).coerceIn(0.08f, 0.36f)
            val nowMs = System.currentTimeMillis()

            if (_isSpeaking.value) {
                if (normalizedLevel >= bargeInThreshold) {
                    consecutiveBargeInFrames++
                    if (consecutiveBargeInFrames >= 2 && nowMs - lastBargeInTimestampMs > 320L) {
                        lastBargeInTimestampMs = nowMs
                        consecutiveBargeInFrames = 0
                        interruptPlaybackImmediately()
                        onBargeInDetected()
                    }
                } else {
                    consecutiveBargeInFrames = 0
                }
            } else {
                consecutiveBargeInFrames = 0
            }
            }
        } finally {
            // Release recorder on the capture thread right after loop exits so read() never races release().
            releaseRecorderIfMatching(recorder)
        }
    }

    private fun releaseRecorderIfMatching(recorder: AudioRecord) {
        synchronized(recordLock) {
            try {
                echoCanceler?.release()
            } catch (_: Exception) {
            }
            echoCanceler = null
            try {
                noiseSuppressor?.release()
            } catch (_: Exception) {
            }
            noiseSuppressor = null
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            } catch (_: Exception) {
            }
            try {
                recorder.release()
            } catch (_: Exception) {
            }
            if (audioRecord === recorder) {
                audioRecord = null
            }
        }
    }

    /**
     * Enqueues a raw 24 kHz 16-bit mono PCM audio chunk streamed from Gemini Live.
     */
    fun enqueuePcm24kOutput(pcmBytes: ByteArray) {
        if (!audioOutputEnabled.get() || pcmBytes.isEmpty()) return
        if (playbackConsumerStarted.compareAndSet(false, true)) {
            startPlaybackConsumer()
        }
        val currentEpoch = playbackEpoch.get()
        outputChannel.trySend(PcmOutputChunk(epoch = currentEpoch, pcmBytes = pcmBytes))
    }

    /**
     * Immediately halts all active Gemini audio playback and discards any queued audio
     * chunks so user speech always takes instant priority with zero overlap.
     */
    fun interruptPlaybackImmediately() {
        playbackEpoch.incrementAndGet()
        // Drain all buffered PCM frames belonging to the interrupted response.
        while (outputChannel.tryReceive().isSuccess) {
            // discard
        }

        synchronized(trackLock) {
            try {
                audioTrack?.let { track ->
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        track.pause()
                    }
                    track.flush()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error flushing AudioTrack on interrupt", e)
            }
        }

        if (_isSpeaking.value) {
            _isSpeaking.value = false
            onPlaybackStateChanged(false)
        }
        _speechAmplitude.value = 0f
        abandonAudioFocus()
    }

    private fun startPlaybackConsumer() {
        playbackJob?.cancel()
        playbackJob = scope.launch(Dispatchers.IO) {
            for (chunk in outputChannel) {
                if (!isActive) break
                if (chunk.epoch != playbackEpoch.get() || !audioOutputEnabled.get()) {
                    continue
                }
                writePcmChunkToTrack(chunk.pcmBytes, chunk.epoch)
            }
        }
    }

    private fun ensureAudioTrackLocked(): AudioTrack? {
        audioTrack?.let { existing ->
            if (existing.state == AudioTrack.STATE_INITIALIZED) {
                return existing
            }
        }

        val minBuf = AudioTrack.getMinBufferSize(
            OUTPUT_SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf == AudioTrack.ERROR || minBuf == AudioTrack.ERROR_BAD_VALUE) {
            Log.e(TAG, "Invalid AudioTrack buffer size: $minBuf")
            return null
        }

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(OUTPUT_SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        return try {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuf * 2, 4800))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .also { audioTrack = it }
        } catch (e: Exception) {
            Log.e(TAG, "Failed creating 24kHz AudioTrack", e)
            null
        }
    }

    private fun writePcmChunkToTrack(pcmBytes: ByteArray, chunkEpoch: Long) {
        if (chunkEpoch != playbackEpoch.get()) return

        // Calculate real output speech RMS so the Lava orb animates directly from Gemini's voice.
        _speechAmplitude.value = computePcm16Level(pcmBytes)

        val wasSpeaking = _isSpeaking.value
        if (!wasSpeaking) {
            requestAudioFocus()
            _isSpeaking.value = true
            onPlaybackStateChanged(true)
        }
        lastAudioPlayTimestampMs.set(System.currentTimeMillis())
        schedulePlaybackIdleReset()

        synchronized(trackLock) {
            if (chunkEpoch != playbackEpoch.get()) return
            val track = ensureAudioTrackLocked() ?: return
            try {
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    track.play()
                }
                var offset = 0
                while (offset < pcmBytes.size && chunkEpoch == playbackEpoch.get()) {
                    val toWrite = minOf(pcmBytes.size - offset, 1920)
                    val written = track.write(pcmBytes, offset, toWrite)
                    if (written <= 0) break
                    offset += written
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error writing Gemini PCM audio chunk", e)
            }
        }
    }

    private fun schedulePlaybackIdleReset() {
        playbackIdleWatcherJob?.cancel()
        playbackIdleWatcherJob = scope.launch {
            delay(380L)
            val elapsed = System.currentTimeMillis() - lastAudioPlayTimestampMs.get()
            if (elapsed >= 360L && _isSpeaking.value) {
                _isSpeaking.value = false
                _speechAmplitude.value = 0f
                onPlaybackStateChanged(false)
                abandonAudioFocus()
            }
        }
    }

    private fun computePcm16Level(pcmBytes: ByteArray): Float {
        val sampleCount = pcmBytes.size / 2
        if (sampleCount == 0) return 0f
        var sumSq = 0.0
        var i = 0
        while (i + 1 < pcmBytes.size) {
            val lo = pcmBytes[i].toInt() and 0xFF
            val hi = pcmBytes[i + 1].toInt()
            val sample = (hi shl 8) or lo
            sumSq += sample * sample
            i += 2
        }
        val rms = sqrt(sumSq / sampleCount).toFloat()
        return (rms / 7000f).coerceIn(0f, 1f)
    }

    private fun requestAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .build()
                focusRequest = req
                audioManager.requestAudioFocus(req)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Audio focus request failed", e)
        }
    }

    private fun abandonAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                focusRequest = null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Audio focus abandon failed", e)
        }
    }

    fun stopListening() {
        _isListening.value = false
        _micAmplitude.value = 0f
        synchronized(recordLock) {
            try {
                audioRecord?.stop()
            } catch (_: Exception) {
            }
        }
        val activeJob = recordJob
        recordJob = null
        activeJob?.cancel()
        if (activeJob == null) {
            audioRecord?.let { releaseRecorderIfMatching(it) }
        }
    }

    fun release() {
        interruptPlaybackImmediately()
        stopListening()
        playbackIdleWatcherJob?.cancel()
        playbackJob?.cancel()
        outputChannel.close()
        synchronized(trackLock) {
            try {
                audioTrack?.stop()
            } catch (_: Exception) {
            }
            try {
                audioTrack?.release()
            } catch (_: Exception) {
            }
            audioTrack = null
        }
        scope.cancel()
    }
}
