// VseeCast — takes encoded video/audio once and fans it out to every viewer.
// Copyright (c) 2026 RPautomation
package com.rpautomation.vseecast

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class StreamHub(@Volatile var audioExpected: Boolean, private val requestKeyframe: () -> Unit) {

    companion object {
        private const val MAX_QUEUED = 240          // roughly 3 seconds of video + audio
        private const val DEAD_AFTER_MS = 15_000L
    }

    @Volatile private var video: Fmp4.VideoConfig? = null
    @Volatile private var audio: Fmp4.AudioConfig? = null
    @Volatile var closed = false
        private set

    private val viewers = CopyOnWriteArrayList<Viewer>()
    private val seq = java.util.concurrent.atomic.AtomicInteger(1)

    // A video frame is held until the next one arrives, so its duration is exact.
    private class Held(val data: ByteArray, val ticks: Long, val key: Boolean)
    private var held: Held? = null

    val viewerCount: Int get() = viewers.size

    fun setVideo(c: Fmp4.VideoConfig) { video = c }
    fun setAudio(c: Fmp4.AudioConfig) { audio = c; audioExpected = true }

    /** Sound isn't available: new viewers get picture only instead of waiting for it. */
    fun noAudio() { audio = null; audioExpected = false }

    fun onVideo(annexB: ByteArray, ptsUs: Long, key: Boolean) {
        val data = Fmp4.toLengthPrefixed(annexB)
        if (data.isEmpty()) return
        val now = Held(data, ptsUs * 9 / 100, key)
        val prev = held
        held = now
        if (prev != null) {
            val dur = (now.ticks - prev.ticks).coerceAtLeast(1).toInt()
            offer(Fmp4.fragment(Fmp4.VIDEO_TRACK, seq.getAndIncrement(), prev.ticks, dur, prev.key, prev.data))
        }
    }

    /** [samplePos] is the position in audio samples on the same clock as the video timestamps. */
    fun onAudio(aac: ByteArray, samplePos: Long) {
        offer(Fmp4.fragment(Fmp4.AUDIO_TRACK, seq.getAndIncrement(), samplePos, 1024, true, aac))
    }

    private fun offer(f: Fmp4.Fragment) {
        for (v in viewers) v.offer(f)
    }

    fun close() {
        closed = true
        viewers.clear()
    }

    fun open(): Viewer = Viewer().also { viewers += it; requestKeyframe() }

    inner class Viewer {
        private val queue = LinkedBlockingQueue<Fmp4.Fragment>()
        private var waitingForKey = true
        private var videoBase = -1L
        private var audioBase = 0L
        @Volatile private var lastTake = System.currentTimeMillis()
        @Volatile var dead = false
            private set
        var onDead: (() -> Unit)? = null

        /** The header, once the encoders have reported their formats. Null if sharing stopped or timed out. */
        fun header(timeoutMs: Long = 8000): Pair<String, ByteArray>? {
            val end = System.currentTimeMillis() + timeoutMs
            while (!closed && System.currentTimeMillis() < end) {
                val v = video
                val a = audio
                if (v != null && (a != null || !audioExpected)) {
                    withAudio = a
                    return listOfNotNull(v.codec, a?.codec).joinToString(",") to Fmp4.initSegment(v, a)
                }
                Thread.sleep(30)
            }
            return null
        }

        @Volatile private var withAudio: Fmp4.AudioConfig? = null

        @Synchronized
        internal fun offer(f: Fmp4.Fragment) {
            if (dead) return
            val a = withAudio
            if (waitingForKey) {
                if (f.track != Fmp4.VIDEO_TRACK || !f.key) return
                waitingForKey = false
                if (videoBase < 0) {
                    videoBase = f.ticks
                    if (a != null) audioBase = f.ticks * a.sampleRate / Fmp4.VIDEO_TIMESCALE
                }
            }
            if (f.track == Fmp4.AUDIO_TRACK && (a == null || f.ticks < audioBase)) return
            if (queue.size >= MAX_QUEUED) {
                // Viewer can't keep up: skip ahead to the next keyframe instead of falling behind.
                queue.clear()
                waitingForKey = true
                requestKeyframe()
                if (System.currentTimeMillis() - lastTake > DEAD_AFTER_MS) {
                    dead = true
                    onDead?.invoke()
                }
                return
            }
            queue.offer(f)
        }

        /** Next piece of the stream; null means nothing arrived in time (check [closed] and [dead]). */
        fun take(): ByteArray? {
            lastTake = System.currentTimeMillis()
            val f = queue.poll(500, TimeUnit.MILLISECONDS) ?: return null
            return f.rebased(if (f.track == Fmp4.VIDEO_TRACK) videoBase else audioBase)
        }

        fun close() { viewers.remove(this) }
    }
}
