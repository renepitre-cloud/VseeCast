// VseeCast — watch and control a shared device from a phone, tablet, Firestick or another box.
// Copyright (c) 2026 RPautomation
package com.rpautomation.vseecast

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class ViewerActivity : Activity() {

    companion object {
        const val EXTRA_HOST = "host"
        const val EXTRA_PIN = "pin"
        private const val PREF_HOST = "watch_host"
        private const val PREF_PIN = "watch_pin"
    }

    private val main = Handler(Looper.getMainLooper())
    private val net = Executors.newSingleThreadExecutor()   // finding and signing in
    private val keys = Executors.newSingleThreadExecutor()  // buttons, in order
    private val keysWaiting = AtomicInteger(0)
    private val prefs by lazy { getSharedPreferences("vseecast", Context.MODE_PRIVATE) }
    private val touch by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) }

    private lateinit var root: LinearLayout
    private lateinit var stage: FrameLayout
    private lateinit var aspect: AspectRatioFrameLayout
    private lateinit var video: SurfaceView
    private lateinit var message: TextView
    private lateinit var toggle: Button
    private lateinit var remote: ScrollView

    private var player: ExoPlayer? = null
    private var host = ""
    private var pin = ""
    private var visible = false
    private var remoteOpen = false
    private var backHeld = false
    private var attempt = 0
    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        host = intent.getStringExtra(EXTRA_HOST) ?: prefs.getString(PREF_HOST, "")!!
        pin = intent.getStringExtra(EXTRA_PIN) ?: prefs.getString(PREF_PIN, "")!!
        buildUi()
        arrange()
    }

    override fun onStart() {
        super.onStart()
        visible = true
        connect()
    }

    override fun onStop() {
        visible = false
        attempt++
        main.removeCallbacksAndMessages(null)
        releasePlayer()
        dialog?.dismiss()
        super.onStop()
    }

    override fun onDestroy() {
        net.shutdownNow()
        keys.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------ connecting

    private fun connect() {
        val me = ++attempt
        releasePlayer()
        say(if (host.isEmpty()) "Looking for your vSeeBox…" else "Connecting…")
        val h = host
        val p = pin
        net.execute {
            if (h.isNotEmpty()) {
                val reply = try { ShareClient.request(h, "/api/check", p) } catch (_: Exception) { null }
                if (reply != null) {
                    onMain(me) {
                        if (reply.code == 200) {
                            prefs.edit().putString(PREF_HOST, h).putString(PREF_PIN, p).apply()
                            play(me)
                        } else askPin(if (p.isEmpty() && reply.code == 401) null else reply.error)
                    }
                    return@execute
                }
            }
            // Nothing saved, or the box has a new address.
            val boxes = ShareClient.discover()
            onMain(me) {
                when {
                    boxes.size == 1 -> { host = boxes[0].host; connect() }
                    boxes.isEmpty() -> notFound()
                    else -> show(AlertDialog.Builder(this).setTitle("Choose a device")
                        .setItems(boxes.map { "${it.name}  •  ${it.host}" }.toTypedArray()) { _, i ->
                            host = boxes[i].host; connect()
                        }.setOnCancelListener { finish() })
                }
            }
        }
    }

    private fun onMain(me: Int, f: () -> Unit) = main.post { if (visible && me == attempt) f() }

    private fun show(b: AlertDialog.Builder) {
        dialog?.dismiss()
        dialog = b.show()
    }

    private fun notFound() {
        say("")
        show(AlertDialog.Builder(this)
            .setTitle("Can't find your vSeeBox")
            .setMessage("On the box, open VseeCast and choose Share this screen. Both devices need to be on the same home network.")
            .setPositiveButton("Try again") { _, _ -> connect() }
            .setNeutralButton("Enter address") { _, _ ->
                ask("Box address", "192.168.2.103", host, InputType.TYPE_CLASS_PHONE, 15) { host = it; connect() }
            }
            .setNegativeButton("Close") { _, _ -> finish() }
            .setOnCancelListener { finish() })
    }

    private fun askPin(error: String?) {
        say("")
        ask(error ?: "PIN shown on the vSeeBox", "6 digits", "", InputType.TYPE_CLASS_NUMBER, 6) { pin = it; connect() }
    }

    private fun ask(title: String, hint: String, value: String, type: Int, max: Int, done: (String) -> Unit) {
        val e = EditText(this).apply {
            inputType = type
            this.hint = hint
            setText(value)
            setSingleLine()
            filters = arrayOf(InputFilter.LengthFilter(max))
        }
        val box = FrameLayout(this).apply { setPadding(dp(24), dp(8), dp(24), 0); addView(e) }
        show(AlertDialog.Builder(this).setTitle(title).setView(box)
            .setPositiveButton("OK") { _, _ -> done(e.text.toString().trim()) }
            .setNegativeButton("Close") { _, _ -> finish() }
            .setOnCancelListener { finish() })
        e.setOnEditorActionListener { _, _, ev ->
            if (ev == null || ev.action == KeyEvent.ACTION_DOWN) {
                dialog?.dismiss()
                done(e.text.toString().trim())
            }
            true
        }
        e.requestFocus()
    }

    // ------------------------------------------------------------ playing

    @OptIn(UnstableApi::class)
    private fun play(me: Int) {
        val http = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(5000)
            .setReadTimeoutMs(10_000)
            .setDefaultRequestProperties(mapOf(ShareClient.PIN_HEADER to pin))
        val source = ProgressiveMediaSource.Factory(http)
            .createMediaSource(MediaItem.fromUri(ShareClient.base(host) + "/live.mp4"))
        val p = ExoPlayer.Builder(this)
            .setLoadControl(DefaultLoadControl.Builder()
                .setBufferDurationsMs(1000, 5000, 250, 400)
                .setPrioritizeTimeOverSizeThresholds(true).build())
            .build()
        player = p
        p.setVideoSurfaceView(video)
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) retry(me, "The box stopped sharing. Reconnecting…")
            }
            override fun onRenderedFirstFrame() {
                android.util.Log.i("VseeCast", "viewer: first frame")
                say(if (touch) "" else "Hold Back to leave  •  Menu for more buttons", 5000)
            }
            override fun onPlayerError(error: PlaybackException) {
                val code = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
                if (code == 401 || code == 429) askPin("Wrong PIN") else retry(me, "Lost the picture. Reconnecting…")
            }
        })
        p.setMediaSource(source)
        p.prepare()
        p.playWhenReady = true
        keepLive(me)
    }

    /** Plays slightly faster when the buffer grows, so the picture stays close to live. */
    private fun keepLive(me: Int) {
        main.postDelayed({
            val p = player
            if (p != null && me == attempt) {
                val behind = p.totalBufferedDuration
                val speed = if (behind > 900) 1.08f else if (behind < 450) 1f else p.playbackParameters.speed
                if (speed != p.playbackParameters.speed) p.setPlaybackSpeed(speed)
                keepLive(me)
            }
        }, 500)
    }

    private fun retry(me: Int, why: String) {
        if (me != attempt) return
        releasePlayer()
        say(why)
        main.postDelayed({ if (visible && me == attempt) connect() }, 2000)
    }

    private fun releasePlayer() {
        player?.release()
        player = null
    }

    // ------------------------------------------------------------ remote control

    private fun send(k: String) = post("/api/key?k=$k", null)

    private fun record(on: Boolean) = post("/api/plan/record", JSONObject().put("on", on).toString(),
        if (on) "Recording to your PC" else "Recording stopped. The PC is saving it.")

    private fun post(path: String, body: String?, done: String? = null) {
        if (player == null || keysWaiting.get() > 2) return
        keysWaiting.incrementAndGet()
        val h = host
        val p = pin
        val me = attempt
        keys.execute {
            val error = try { ShareClient.request(h, path, p, "POST", body).error }
            catch (_: Exception) { "Can't reach the box." }
            finally { keysWaiting.decrementAndGet() }
            (error ?: done)?.let { onMain(me) { say(it, 6000) } }
        }
    }

    private val keyMap = mapOf(
        KeyEvent.KEYCODE_DPAD_UP to "up", KeyEvent.KEYCODE_DPAD_DOWN to "down",
        KeyEvent.KEYCODE_DPAD_LEFT to "left", KeyEvent.KEYCODE_DPAD_RIGHT to "right",
        KeyEvent.KEYCODE_DPAD_CENTER to "ok", KeyEvent.KEYCODE_ENTER to "ok",
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to "playpause", KeyEvent.KEYCODE_MEDIA_REWIND to "rewind",
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD to "forward")

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val down = e.action == KeyEvent.ACTION_DOWN
        if (e.keyCode == KeyEvent.KEYCODE_MENU) {
            if (down && e.repeatCount == 0) setRemoteOpen(!remoteOpen)
            return true
        }
        if (e.keyCode == KeyEvent.KEYCODE_BACK) {
            if (remoteOpen && !touch) {
                if (!down) setRemoteOpen(false)
                return true
            }
            if (touch || player == null) return super.dispatchKeyEvent(e)
            // Firestick / TV remote: short Back goes to the box, holding it leaves.
            if (down) {
                if (e.repeatCount == 0) backHeld = false
                else if (!backHeld && e.eventTime - e.downTime > 700) { backHeld = true; finish() }
            } else if (!backHeld) send("back")
            return true
        }
        val k = keyMap[e.keyCode]
        // While the on-screen remote is open on a TV, the arrows move between its buttons.
        if (k != null && player != null && !(remoteOpen && !touch)) {
            if (down && (e.repeatCount == 0 || e.repeatCount % 3 == 0)) send(k)
            return true
        }
        return super.dispatchKeyEvent(e)
    }

    // ------------------------------------------------------------ screen

    private fun say(text: String, clearAfterMs: Long = 0) {
        message.text = text
        message.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        if (clearAfterMs > 0) main.postDelayed({ if (message.text == text) say("") }, clearAfterMs)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    @OptIn(UnstableApi::class)
    private fun buildUi() {
        video = SurfaceView(this)
        video.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_UP && v.width > 0) {
                val x = e.x / v.width
                val y = e.y / v.height
                if (x in 0f..1f && y in 0f..1f)
                    post("/api/tap?x=%.4f&y=%.4f".format(java.util.Locale.US, x, y), null)
            }
            true
        }
        aspect = AspectRatioFrameLayout(this).apply { setAspectRatio(16f / 9f); addView(video) }
        message = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = shape("#EE0F2A44")
        }
        toggle = button("Remote") { setRemoteOpen(!remoteOpen) }
        stage = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(aspect, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            addView(message, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                .apply { setMargins(dp(16), dp(16), dp(16), dp(28)) })
            addView(toggle, FrameLayout.LayoutParams(-2, dp(44), Gravity.TOP or Gravity.END)
                .apply { setMargins(dp(12), dp(12), dp(12), dp(12)) })
        }
        toggle.alpha = 0.75f

        fun row(vararg items: Pair<String, String>?) = LinearLayout(this).apply {
            for (it in items) {
                val v: View = if (it == null) View(this@ViewerActivity) else button(it.first) { send(it.second) }
                addView(v, LinearLayout.LayoutParams(0, dp(50), 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
            }
        }
        val pad = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            addView(row(null, "▲" to "up", null))
            addView(row("◀" to "left", "OK" to "ok", "▶" to "right"))
            addView(row(null, "▼" to "down", null))
            addView(row("Back" to "back", "Home" to "home", "Apps" to "recents"))
            addView(row("Rew" to "rewind", "Play" to "playpause", "Fwd" to "forward"))
            addView(row("Vol −" to "voldown", "Mute" to "mute", "Vol +" to "volup"))
            val full = LinearLayout.LayoutParams(-1, dp(50)).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
            addView(LinearLayout(this@ViewerActivity).apply {
                for ((label, on) in listOf("● Record" to true, "■ Stop rec" to false))
                    addView(button(label) { record(on) }, LinearLayout.LayoutParams(0, dp(50), 1f)
                        .apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
            })
            addView(button("Channels and timers") {
                startActivity(Intent(this@ViewerActivity, RecordingsActivity::class.java)
                    .putExtra(EXTRA_HOST, host).putExtra(EXTRA_PIN, pin))
            }, LinearLayout.LayoutParams(full))
            addView(button("Type on the box") { askText() }, full)
            addView(button("Leave") { finish() }, LinearLayout.LayoutParams(full))
        }
        remote = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F2A44"))
            isFillViewport = true
            addView(pad)
        }
        root = LinearLayout(this).apply { setBackgroundColor(Color.BLACK); addView(stage); addView(remote) }
        setContentView(root)
    }

    private fun askText() {
        val e = EditText(this).apply { setSingleLine(); filters = arrayOf(InputFilter.LengthFilter(500)) }
        val box = FrameLayout(this).apply { setPadding(dp(24), dp(8), dp(24), 0); addView(e) }
        show(AlertDialog.Builder(this).setTitle("Type on the box").setView(box)
            .setPositiveButton("Send") { _, _ -> post("/api/text", e.text.toString()) }
            .setNegativeButton("Cancel", null))
        e.requestFocus()
    }

    private fun shape(color: String) = GradientDrawable().apply {
        setColor(Color.parseColor(color))
        cornerRadius = dp(8).toFloat()
    }

    private fun button(label: String, click: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 16f
        setTextColor(Color.WHITE)
        setPadding(dp(10), 0, dp(10), 0)
        stateListAnimator = null
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), shape("#1E88E5"))
            addState(intArrayOf(android.R.attr.state_focused), shape("#1E88E5"))
            addState(intArrayOf(), shape("#1D4569"))
        }
        setOnClickListener { click() }
    }

    private fun setRemoteOpen(open: Boolean) {
        remoteOpen = open
        arrange()
        if (open && !touch) remote.requestFocus()
    }

    /** Portrait phone: picture on top, remote below. Landscape and TV: full picture, remote slides in. */
    private fun arrange() {
        val portrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        toggle.visibility = if (portrait || !touch) View.GONE else View.VISIBLE
        remote.visibility = if (portrait || remoteOpen) View.VISIBLE else View.GONE
        if (portrait) {
            root.orientation = LinearLayout.VERTICAL
            val w = resources.displayMetrics.widthPixels
            stage.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, w * 9 / 16)
            remote.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        } else {
            root.orientation = LinearLayout.HORIZONTAL
            stage.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            remote.layoutParams = LinearLayout.LayoutParams(dp(250), ViewGroup.LayoutParams.MATCH_PARENT)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        arrange()
    }
}
