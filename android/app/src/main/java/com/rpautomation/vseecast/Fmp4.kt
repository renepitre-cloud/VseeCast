// VseeCast — minimal fragmented-MP4 writer (H.264 + AAC), one sample per fragment.
// Plays in ExoPlayer and in any browser with Media Source Extensions.
// Copyright (c) 2026 RPautomation
package com.rpautomation.vseecast

import java.io.ByteArrayOutputStream

object Fmp4 {
    const val VIDEO_TRACK = 1
    const val AUDIO_TRACK = 2
    const val VIDEO_TIMESCALE = 90_000

    class VideoConfig(val width: Int, val height: Int, val sps: ByteArray, val pps: ByteArray) {
        val codec: String
            get() = "avc1.%02X%02X%02X".format(sps[1].toInt() and 255, sps[2].toInt() and 255, sps[3].toInt() and 255)
    }

    class AudioConfig(val sampleRate: Int, val channels: Int, val asc: ByteArray) {
        val codec: String get() = "mp4a.40.2"
    }

    /** One encoded sample wrapped as moof + mdat. */
    class Fragment(
        val track: Int,
        val key: Boolean,
        val ticks: Long,
        private val bytes: ByteArray,
        private val tfdtOffset: Int
    ) {
        /** The fragment with its timestamp moved so the viewer's stream starts at zero. */
        fun rebased(baseTicks: Long): ByteArray {
            val out = bytes.copyOf()
            val t = ticks - baseTicks
            for (i in 0 until 8) out[tfdtOffset + i] = (t ushr (56 - 8 * i)).toByte()
            return out
        }
    }

    private class W {
        val o = ByteArrayOutputStream()
        fun u8(v: Int) = apply { o.write(v) }
        fun u16(v: Int) = apply { u8(v ushr 8); u8(v) }
        fun u32(v: Int) = apply { u16(v ushr 16); u16(v) }
        fun u64(v: Long) = apply { u32((v ushr 32).toInt()); u32(v.toInt()) }
        fun zeros(n: Int) = apply { repeat(n) { u8(0) } }
        fun raw(b: ByteArray) = apply { o.write(b, 0, b.size) }
        fun tag(s: String) = raw(s.toByteArray(Charsets.US_ASCII))
        fun matrix() = apply {
            for (v in intArrayOf(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000)) u32(v)
        }
        fun bytes(): ByteArray = o.toByteArray()
    }

    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        val w = W().u32(8 + parts.sumOf { it.size }).tag(type)
        for (p in parts) w.raw(p)
        return w.bytes()
    }

    fun initSegment(v: VideoConfig, a: AudioConfig?): ByteArray {
        val ftyp = box("ftyp", W().tag("iso5").u32(512).tag("iso5").tag("iso6").tag("mp41").bytes())
        val mvhd = box("mvhd", W().u32(0).u32(0).u32(0).u32(1000).u32(0)
            .u32(0x10000).u16(0x100).zeros(10).matrix().zeros(24).u32(3).bytes())
        val parts = arrayListOf(mvhd, trak(VIDEO_TRACK, VIDEO_TIMESCALE, v, null))
        var trex = trex(VIDEO_TRACK)
        if (a != null) {
            parts += trak(AUDIO_TRACK, a.sampleRate, null, a)
            trex += trex(AUDIO_TRACK)
        }
        parts += box("mvex", trex)
        return ftyp + box("moov", *parts.toTypedArray())
    }

    private fun trex(id: Int) = box("trex", W().u32(0).u32(id).u32(1).u32(0).u32(0).u32(0).bytes())

    private fun trak(id: Int, timescale: Int, v: VideoConfig?, a: AudioConfig?): ByteArray {
        val tkhd = box("tkhd", W().u32(3).u32(0).u32(0).u32(id).u32(0).u32(0).zeros(8)
            .u16(0).u16(0).u16(if (a != null) 0x100 else 0).u16(0).matrix()
            .u32((v?.width ?: 0) shl 16).u32((v?.height ?: 0) shl 16).bytes())
        val mdhd = box("mdhd", W().u32(0).u32(0).u32(0).u32(timescale).u32(0).u16(0x55C4).u16(0).bytes())
        val hdlr = box("hdlr", W().u32(0).u32(0).tag(if (v != null) "vide" else "soun").zeros(12)
            .tag("VseeCast").u8(0).bytes())
        val head = if (v != null) box("vmhd", W().u32(1).zeros(8).bytes()) else box("smhd", W().u32(0).u32(0).bytes())
        val dinf = box("dinf", box("dref", W().u32(0).u32(1).bytes(), box("url ", W().u32(1).bytes())))
        val entry = if (v != null) avc1(v) else mp4a(a!!)
        val stbl = box("stbl",
            box("stsd", W().u32(0).u32(1).bytes(), entry),
            box("stts", W().u32(0).u32(0).bytes()),
            box("stsc", W().u32(0).u32(0).bytes()),
            box("stsz", W().u32(0).u32(0).u32(0).bytes()),
            box("stco", W().u32(0).u32(0).bytes()))
        return box("trak", tkhd, box("mdia", mdhd, hdlr, box("minf", head, dinf, stbl)))
    }

    private fun avc1(v: VideoConfig): ByteArray {
        val avcc = box("avcC", W().u8(1).raw(v.sps.copyOfRange(1, 4)).u8(0xFF)
            .u8(0xE1).u16(v.sps.size).raw(v.sps).u8(1).u16(v.pps.size).raw(v.pps).bytes())
        return box("avc1", W().zeros(6).u16(1).zeros(16).u16(v.width).u16(v.height)
            .u32(0x480000).u32(0x480000).u32(0).u16(1).zeros(32).u16(24).u16(0xFFFF).bytes(), avcc)
    }

    private fun mp4a(a: AudioConfig): ByteArray {
        val dsi = W().u8(5).u8(a.asc.size).raw(a.asc).bytes()
        val dcd = W().u8(4).u8(13 + dsi.size).u8(0x40).u8(0x15).zeros(3).u32(128_000).u32(128_000).raw(dsi).bytes()
        val sl = W().u8(6).u8(1).u8(2).bytes()
        val es = W().u32(0).u8(3).u8(3 + dcd.size + sl.size).u16(AUDIO_TRACK).u8(0).raw(dcd).raw(sl).bytes()
        return box("mp4a", W().zeros(6).u16(1).zeros(8).u16(a.channels).u16(16).u32(0)
            .u32(a.sampleRate shl 16).bytes(), box("esds", es))
    }

    fun fragment(track: Int, seq: Int, ticks: Long, duration: Int, key: Boolean, data: ByteArray): Fragment {
        val mfhd = box("mfhd", W().u32(0).u32(seq).bytes())
        val tfhd = box("tfhd", W().u32(0x020000).u32(track).bytes())
        val tfdt = box("tfdt", W().u32(0x01000000).u64(ticks).bytes())
        val trunSize = 8 + 4 + 4 + 4 + 12
        val moofSize = 8 + mfhd.size + 8 + tfhd.size + tfdt.size + trunSize
        val trun = box("trun", W().u32(0x000701).u32(1).u32(moofSize + 8)
            .u32(duration).u32(data.size).u32(if (key) 0x02000000 else 0x01010000).bytes())
        val moof = box("moof", mfhd, box("traf", tfhd, tfdt, trun))
        check(moof.size == moofSize)
        val tfdtOffset = 8 + mfhd.size + 8 + tfhd.size + 12
        return Fragment(track, key, ticks, moof + box("mdat", data), tfdtOffset)
    }

    /** Splits an Annex-B buffer (00 00 01 start codes) into NAL units. */
    fun nalUnits(b: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 2 < b.size) {
            if (b[i + 2] > 1) i += 3
            else if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) { starts += i + 3; i += 3 }
            else i++
        }
        return starts.mapIndexedNotNull { n, s ->
            var e = if (n + 1 < starts.size) starts[n + 1] - 3 else b.size
            while (e > s && b[e - 1].toInt() == 0) e--
            if (e > s) b.copyOfRange(s, e) else null
        }
    }

    /** Annex-B access unit -> length-prefixed, without the parameter sets already in the header. */
    fun toLengthPrefixed(b: ByteArray): ByteArray {
        val w = W()
        for (n in nalUnits(b)) {
            val type = n[0].toInt() and 31
            if (type == 7 || type == 8 || type == 9) continue
            w.u32(n.size).raw(n)
        }
        return w.bytes()
    }
}
