// VseeCast — shares this device's screen until stopped. Keeps running behind other apps.
// Copyright (c) 2026 RPautomation
package com.rpautomation.vseecast

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.security.SecureRandom
import kotlin.concurrent.thread

class ShareService : Service() {

    companion object {
        const val PORT = 7890
        const val DISCOVERY_PORT = 7891
        const val DISCOVERY_WORD = "VSEECAST_SHARE_DISCOVER"
        const val APP_ID = "VseeCastShare"
        private const val TAG = "VseeCast"
        private const val EXTRA_CODE = "code"
        private const val EXTRA_DATA = "data"
        private const val EXTRA_HEIGHT = "height"
        private const val ACTION_STOP = "stop"
        private const val CHANNEL = "share"
        private const val PREF_PIN = "share_pin"
        private const val PREF_PLAN = "record_plan"

        @Volatile var running = false
            private set
        /** Told on the main thread whenever sharing starts, stops or fails (message). */
        var listener: ((String?) -> Unit)? = null

        fun start(c: Context, code: Int, data: Intent, height: Int) {
            val i = Intent(c, ShareService::class.java)
                .putExtra(EXTRA_CODE, code).putExtra(EXTRA_DATA, data).putExtra(EXTRA_HEIGHT, height)
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i)
        }

        fun stop(c: Context) { c.stopService(Intent(c, ShareService::class.java)) }

        private fun prefs(c: Context) = c.getSharedPreferences("vseecast", Context.MODE_PRIVATE)

        fun pin(c: Context): String = prefs(c).getString(PREF_PIN, null) ?: newPin(c)

        fun newPin(c: Context): String {
            val p = "%06d".format(java.util.Locale.US, SecureRandom().nextInt(1_000_000))
            prefs(c).edit().putString(PREF_PIN, p).apply()
            return p
        }

        fun deviceName(): String {
            val maker = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
            return if (Build.MODEL.startsWith(maker, ignoreCase = true)) Build.MODEL else "$maker ${Build.MODEL}"
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var video: ScreenEncoder? = null
    private var audio: AudioEncoder? = null
    private var hub: StreamHub? = null
    private var server: ShareServer? = null
    private var discovery: DiscoveryResponder? = null
    private var wake: PowerManager.WakeLock? = null
    private var screen: PowerManager.WakeLock? = null
    private var planner: RecordPlanner? = null
    @Volatile private var ticking = true
    private var wifi: WifiManager.WifiLock? = null
    private var multicast: WifiManager.MulticastLock? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() { stopSelf() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        try {
            if (Build.VERSION.SDK_INT >= 29)
                startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            else startForeground(1, notification())
            if (projection != null) return START_NOT_STICKY
            @Suppress("DEPRECATION")
            val data = intent?.getParcelableExtra<Intent>(EXTRA_DATA) ?: throw IllegalStateException("no permission")
            begin(intent.getIntExtra(EXTRA_CODE, 0), data, intent.getIntExtra(EXTRA_HEIGHT, 720))
            running = true
            listener?.invoke(null)
        } catch (e: Exception) {
            Log.e(TAG, "share", e)
            fail("Couldn't share the screen: ${e.message}")
        }
        return START_NOT_STICKY
    }

    private fun fail(message: String) {
        main.post { listener?.invoke(message) }
        stopSelf()
    }

    private fun begin(code: Int, data: Intent, height: Int) {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = checkNotNull(manager.getMediaProjection(code, data)) { "permission was not given" }
        projection = p
        p.registerCallback(projectionCallback, main)

        val wantAudio = Build.VERSION.SDK_INT >= 29 &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val h = StreamHub(wantAudio) { video?.requestKeyframe() }
        hub = h

        val onError: (String) -> Unit = { m -> main.post { fail(m) } }
        val (enc, size) = try {
            encoder(height, h, onError)
        } catch (e: Exception) {
            if (height <= 720) throw e
            Log.w(TAG, "1080p not available, using 720p", e)
            encoder(720, h, onError)
        }
        video = enc
        enc.start()
        display = p.createVirtualDisplay("VseeCast", size * 16 / 9, size, 320,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, enc.input, null, null)

        if (wantAudio) startSound(p, h, 1)

        @Suppress("DEPRECATION")
        screen = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "VseeCast:record")
            .apply { setReferenceCounted(false) }
        val plan = RecordPlanner(prefs(this).getString(PREF_PLAN, null), object : RecordPlanner.Box {
            override fun launch(app: String) = launchApp(app)
            override fun key(k: String) = pressKey(k)
            override fun tap(x: Float, y: Float) = withRemote { it.tap(x, y) }
            override fun text(s: String) = withRemote { it.type(s) }
            override fun keepAwake(on: Boolean) { screen?.let { if (on) it.acquire(12 * 3_600_000L) else if (it.isHeld) it.release() } }
            override fun save(json: String) { prefs(this@ShareService).edit().putString(PREF_PLAN, json).apply() }
        })
        planner = plan
        thread(name = "VseeCast-Timers", isDaemon = true) {
            while (ticking) {
                try { plan.tick() } catch (e: Exception) { Log.e(TAG, "timers", e) }
                Thread.sleep(1000)
            }
        }

        val page = assets.open("viewer.html").use { it.readBytes() }
        server = ShareServer(PORT, { pin(this) }, h, object : ShareServer.Callbacks {
            override fun page() = page
            override fun info() = JSONObject().put("app", APP_ID).put("name", deviceName())
                .put("version", MainActivity.VERSION).toString()
            override fun key(k: String) = pressKey(k)
            override fun tap(x: Float, y: Float) = withRemote { it.tap(x, y) }
            override fun text(s: String) = withRemote { it.type(s) }
            override fun plan(post: Boolean, path: String, body: String) = planApi(plan, post, path, body)
        }).also { it.bind(); it.start() }
        discovery = DiscoveryResponder(DISCOVERY_PORT, deviceName(), PORT, MainActivity.VERSION,
            DISCOVERY_WORD, APP_ID).also { it.start() }

        wake = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VseeCast:share").apply { acquire() }
        try {
            val w = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifi = w.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "VseeCast:share").apply { acquire() }
            multicast = w.createMulticastLock("VseeCast:share").apply { acquire() }
        } catch (_: Exception) {
            // Ethernet-only box.
        }
    }

    /** Android's audio service can be briefly busy or restart, so keep trying. */
    private fun startSound(p: MediaProjection, h: StreamHub, attempt: Int) {
        if (Build.VERSION.SDK_INT < 29 || h.closed) return
        audio?.stop()
        audio = null
        try {
            audio = AudioEncoder(p, h) { main.post { startSound(p, h, 1) } }
            Log.i(TAG, "sound capture started, attempt $attempt")
        } catch (e: Exception) {
            Log.w(TAG, "no sound, attempt $attempt", e)
            if (attempt == 5) h.noAudio()
            main.postDelayed({ startSound(p, h, attempt + 1) }, if (attempt < 5) 500 else 10_000)
        }
    }

    private fun encoder(height: Int, h: StreamHub, onError: (String) -> Unit) = ScreenEncoder(
        height * 16 / 9, height, if (height > 720) 8_000_000 else 4_500_000, { h }, onError) to height

    // ------------------------------------------------------------ channels, timers, recording

    private fun planApi(p: RecordPlanner, post: Boolean, path: String, body: String): Pair<Int, String>? {
        try {
            if (!post) return when (path) {
                "/api/plan" -> 200 to p.state().toString()
                "/api/plan/apps" -> 200 to apps().toString()
                else -> null
            }
            val o = JSONObject(body.ifEmpty { "{}" })
            when (path) {
                "/api/plan/channel" -> p.saveChannel(o)
                "/api/plan/timer" -> p.saveTimer(o)
                "/api/plan/delete" -> p.delete(o.getString("id"))
                "/api/plan/launch" -> launchApp(o.getString("app"))?.let { throw RecordPlanner.Bad(it) }
                "/api/plan/test" -> p.tune(o.getString("id"))?.let { throw RecordPlanner.Bad(it) }
                "/api/plan/record" -> p.recordNow(o.getBoolean("on"), o.optString("title"))
                "/api/plan/recorder" -> return 200 to p.recorderReport(o).toString()
                else -> return null
            }
            return 200 to p.state().toString()
        } catch (e: RecordPlanner.Bad) {
            return 409 to JSONObject().put("ok", false).put("error", e.message).toString()
        } catch (_: JSONException) {
            return 400 to "{\"ok\":false,\"error\":\"Bad request\"}"
        }
    }

    private fun apps(): JSONArray {
        val found = java.util.TreeMap<String, String>()
        for (c in listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER))
            for (r in packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(c), 0)) {
                val pkg = r.activityInfo.packageName
                if (pkg != packageName) found.getOrPut(pkg) { r.loadLabel(packageManager).toString() }
            }
        val out = JSONArray()
        found.entries.sortedBy { it.value.lowercase() }.forEach { out.put(JSONObject().put("id", it.key).put("name", it.value)) }
        return out
    }

    /** Opens an app at its first screen, so taught steps always begin from the same place. */
    private fun launchApp(pkg: String): String? = withRemote { remote ->
        val i = packageManager.getLeanbackLaunchIntentForPackage(pkg) ?: packageManager.getLaunchIntentForPackage(pkg)
        if (i == null) "That app isn't installed on the box any more."
        else try {
            remote.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            null
        } catch (e: RuntimeException) {
            "Couldn't open that app: ${e.message}"
        }
    }

    // ------------------------------------------------------------ remote

    private fun withRemote(f: (RemoteControlService) -> String?): String? {
        val r = RemoteControlService.instance
            ?: return "Remote control is off. On the box, open VseeCast, choose Share this screen, then Set up remote control."
        return f(r)
    }

    private fun pressKey(k: String): String? {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        fun volume(direction: Int): String? {
            am.adjustSuggestedStreamVolume(direction, AudioManager.STREAM_MUSIC, AudioManager.FLAG_SHOW_UI)
            return null
        }
        fun media(code: Int): String? {
            val t = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
            am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
            return null
        }
        return when (k) {
            "volup" -> volume(AudioManager.ADJUST_RAISE)
            "voldown" -> volume(AudioManager.ADJUST_LOWER)
            "mute" -> volume(AudioManager.ADJUST_TOGGLE_MUTE)
            "playpause" -> media(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            "rewind" -> media(KeyEvent.KEYCODE_MEDIA_REWIND)
            "forward" -> media(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
            else -> withRemote { it.press(k) }
        }
    }

    // ------------------------------------------------------------ service

    private fun notification(): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val b = if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Screen sharing", NotificationManager.IMPORTANCE_LOW))
            Notification.Builder(this, CHANNEL)
        } else @Suppress("DEPRECATION") Notification.Builder(this)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, ShareService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        @Suppress("DEPRECATION")
        return b.setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("VseeCast is sharing this screen")
            .setContentIntent(open).setOngoing(true)
            .addAction(R.drawable.ic_launcher, "Stop sharing", stop).build()
    }

    override fun onDestroy() {
        running = false
        ticking = false
        server?.close()
        discovery?.close()
        hub?.close()
        display?.release()
        audio?.stop()
        video?.stop()
        projection?.let { it.unregisterCallback(projectionCallback); it.stop() }
        for (release in listOf<() -> Unit>({ wake?.release() }, { screen?.release() }, { wifi?.release() }, { multicast?.release() }))
            try { release() } catch (_: RuntimeException) {}
        main.post { listener?.invoke(null) }
        super.onDestroy()
    }
}
