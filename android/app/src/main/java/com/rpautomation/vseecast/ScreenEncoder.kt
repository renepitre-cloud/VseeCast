// VseeCast — screen -> H.264. Frames go through OpenGL so a still screen keeps producing video.
// Copyright (c) 2026 RPautomation
package com.rpautomation.vseecast

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class ScreenEncoder(
    private val width: Int,
    private val height: Int,
    private val bitrate: Int,
    private val hub: () -> StreamHub,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "VseeCast"
        private const val FRAME_NS = 1_000_000_000L / 30
        private const val IDLE_NS = 100_000_000L
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val VERTEX = """
            attribute vec4 p; attribute vec4 t; uniform mat4 m; varying vec2 c;
            void main() { gl_Position = p; c = (m * t).xy; }"""
        private const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float; varying vec2 c; uniform samplerExternalOES s;
            void main() { gl_FragColor = texture2D(s, c); }"""
    }

    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val codecSurface: Surface
    @Volatile private var running = true
    private val ready = CountDownLatch(1)

    /** The virtual display draws into this. */
    @Volatile var input: Surface? = null
        private set

    init {
        try {
            val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codecSurface = codec.createInputSurface()
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    // Fields, not locals: OpenGL only keeps the raw address, so these must not be garbage collected.
    private val corners = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val texCorners = floats(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)

    private fun floats(vararg f: Float) = ByteBuffer.allocateDirect(f.size * 4).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply { put(f); position(0) }

    private lateinit var glThread: Thread
    private lateinit var drainThread: Thread

    /** Returns once [input] can be used. */
    fun start() {
        glThread = thread(name = "VseeCast-GL") {
            try { renderLoop() } catch (e: Exception) {
                Log.e(TAG, "render", e)
                if (running) onError("Screen capture failed: ${e.message}")
            } finally { ready.countDown() }
        }
        drainThread = thread(name = "VseeCast-H264") {
            try { drainLoop() } catch (e: Exception) {
                Log.e(TAG, "encode", e)
                if (running) onError("Video encoder failed: ${e.message}")
            }
        }
        ready.await(5, TimeUnit.SECONDS)
        checkNotNull(input) { "graphics did not start" }
    }

    fun requestKeyframe() {
        if (!running) return
        try {
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (_: IllegalStateException) {
        }
    }

    fun stop() {
        running = false
        if (::glThread.isInitialized) glThread.join(1500)
        if (::drainThread.isInitialized) drainThread.join(1500)
        try { codec.stop() } catch (_: Exception) {}
        codec.release()
        codecSurface.release()
    }

    private fun drainLoop() {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val i = codec.dequeueOutputBuffer(info, 20_000)
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val f = codec.outputFormat
                val nals = listOf("csd-0", "csd-1").mapNotNull { f.getByteBuffer(it) }.flatMap { b ->
                    Fmp4.nalUnits(ByteArray(b.remaining()).also { b.duplicate().get(it) })
                }
                val sps = nals.first { it[0].toInt() and 31 == 7 }
                val pps = nals.first { it[0].toInt() and 31 == 8 }
                hub().setVideo(Fmp4.VideoConfig(width, height, sps, pps))
            } else if (i >= 0) {
                val b = codec.getOutputBuffer(i)
                if (b != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    b.position(info.offset).limit(info.offset + info.size)
                    val data = ByteArray(info.size).also { b.get(it) }
                    hub().onVideo(data, info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0)
                }
                codec.releaseOutputBuffer(i, false)
            }
        }
    }

    private fun renderLoop() {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        check(EGL14.eglInitialize(display, v, 0, v, 1)) { "eglInitialize" }
        val configs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        EGL14.eglChooseConfig(display, intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE), 0, configs, 0, 1, n, 0)
        check(n[0] > 0) { "no EGL config" }
        val context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        val surface = EGL14.eglCreateWindowSurface(display, configs[0], codecSurface, intArrayOf(EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent" }

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0])
        for (p in intArrayOf(GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER))
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, p, GLES20.GL_LINEAR)
        for (p in intArrayOf(GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T))
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, p, GLES20.GL_CLAMP_TO_EDGE)

        val program = GLES20.glCreateProgram()
        for ((type, src) in listOf(GLES20.GL_VERTEX_SHADER to VERTEX, GLES20.GL_FRAGMENT_SHADER to FRAGMENT)) {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src.trim())
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: " + GLES20.glGetShaderInfoLog(s) }
            GLES20.glAttachShader(program, s)
        }
        GLES20.glLinkProgram(program)
        GLES20.glUseProgram(program)
        val pos = GLES20.glGetAttribLocation(program, "p")
        val uv = GLES20.glGetAttribLocation(program, "t")
        val mat = GLES20.glGetUniformLocation(program, "m")
        GLES20.glEnableVertexAttribArray(pos)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, corners)
        GLES20.glEnableVertexAttribArray(uv)
        GLES20.glVertexAttribPointer(uv, 2, GLES20.GL_FLOAT, false, 0, texCorners)
        GLES20.glViewport(0, 0, width, height)

        val pending = AtomicInteger(0)
        val st = SurfaceTexture(tex[0])
        st.setDefaultBufferSize(width, height)
        st.setOnFrameAvailableListener { pending.incrementAndGet() }
        val s = Surface(st)
        input = s
        ready.countDown()

        try {
            val m = FloatArray(16)
            var lastDraw = 0L
            var next = System.nanoTime()
            var haveFrame = false
            while (running) {
                val now = System.nanoTime()
                if (now < next) {
                    Thread.sleep(((next - now) / 1_000_000).coerceIn(1, 20))
                    continue
                }
                next = maxOf(next + FRAME_NS, now - FRAME_NS)
                var fresh = false
                while (pending.get() > 0) {
                    pending.decrementAndGet()
                    st.updateTexImage()
                    fresh = true
                }
                if (fresh) { st.getTransformMatrix(m); haveFrame = true }
                if (!haveFrame || (!fresh && now - lastDraw < IDLE_NS)) continue
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                GLES20.glUniformMatrix4fv(mat, 1, false, m, 0)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                EGLExt.eglPresentationTimeANDROID(display, surface, now)
                if (!EGL14.eglSwapBuffers(display, surface)) error("eglSwapBuffers")
                lastDraw = now
            }
        } finally {
            input = null
            s.release()
            st.release()
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
        }
    }
}
