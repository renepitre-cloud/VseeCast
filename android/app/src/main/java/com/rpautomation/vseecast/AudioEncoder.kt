// VseeCast — sound played by other apps -> AAC (Android 10 and newer).
// Copyright (c) 2026 RPautomation
package com.rpautomation.vseecast

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.util.Log
import kotlin.concurrent.thread

@SuppressLint("MissingPermission") // ShareService checks RECORD_AUDIO first.
class AudioEncoder(projection: MediaProjection, private val hub: StreamHub, private val onDied: () -> Unit) {

    private companion object {
        const val RATE = 48_000
        const val CHUNK = 1024 * 4               // one AAC frame of 16-bit stereo
        const val MAX_LAG = RATE / 5             // fill with silence when 200 ms behind
    }

    private val record: AudioRecord
    private val codec: MediaCodec
    @Volatile private var running = true
    private val worker: Thread

    init {
        record = AudioRecord.Builder()
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
            .setBufferSizeInBytes(RATE)          // 250 ms
            .setAudioPlaybackCaptureConfig(AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build())
            .build()
        val c = try { MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC) }
        catch (e: Exception) { record.release(); throw e }
        codec = c
        try {
            c.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK * 2)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "sound capture did not start" }
            c.start()
        } catch (e: Exception) {
            record.release()
            c.release()
            throw e
        }
        worker = thread(name = "VseeCast-AAC") {
            try { loop() } catch (e: Exception) {
                if (running) { Log.e("VseeCast", "sound stopped", e); onDied() }
            }
        }
    }

    fun stop() {
        running = false
        worker.join(1000)
        try { record.stop() } catch (_: Exception) {}
        record.release()
        try { codec.stop() } catch (_: Exception) {}
        codec.release()
    }

    private fun loop() {
        val chunk = ByteArray(CHUNK)
        var filled = 0
        val startUs = System.nanoTime() / 1000
        val startPos = startUs * RATE / 1_000_000
        var fed = 0L                             // samples given to the encoder
        var out = 0L                             // samples received from it
        val info = MediaCodec.BufferInfo()
        while (running) {
            var busy = false
            if (filled < CHUNK) {
                val n = record.read(chunk, filled, CHUNK - filled, AudioRecord.READ_NON_BLOCKING)
                if (n < 0) error("sound capture error $n")
                if (n > 0) { filled += n; busy = true }
                val due = (System.nanoTime() / 1000 - startUs) * RATE / 1_000_000
                if (filled < CHUNK && due - fed > MAX_LAG) {
                    // Nothing is playing: keep the timeline moving with silence.
                    chunk.fill(0, filled, CHUNK)
                    filled = CHUNK
                }
                if (filled == CHUNK && fed - due > MAX_LAG) filled = 0   // capture ran ahead: drop
            }
            if (filled == CHUNK) {
                val i = codec.dequeueInputBuffer(0)
                if (i >= 0) {
                    codec.getInputBuffer(i)!!.apply { clear(); put(chunk) }
                    codec.queueInputBuffer(i, 0, CHUNK, startUs + fed * 1_000_000 / RATE, 0)
                    fed += 1024
                    filled = 0
                    busy = true
                }
            }
            while (true) {
                val i = codec.dequeueOutputBuffer(info, 0)
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val b = codec.outputFormat.getByteBuffer("csd-0")!!
                    hub.setAudio(Fmp4.AudioConfig(RATE, 2, ByteArray(b.remaining()).also { b.duplicate().get(it) }))
                    continue
                }
                if (i < 0) break
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val b = codec.getOutputBuffer(i)!!
                    b.position(info.offset).limit(info.offset + info.size)
                    hub.onAudio(ByteArray(info.size).also { b.get(it) }, startPos + out)
                    out += 1024
                }
                codec.releaseOutputBuffer(i, false)
                busy = true
            }
            if (!busy) Thread.sleep(4)
        }
    }
}
