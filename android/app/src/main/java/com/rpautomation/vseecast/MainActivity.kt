// VseeCast — Android TV receiver
// Copyright (c) 2026 RPautomation
package com.rpautomation.vseecast

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.ui.PlayerView
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.util.concurrent.Executors

class MainActivity : Activity() {

    companion object {
        const val CONTROL_PORT = 7878
        const val DISCOVERY_PORT = 7879
        const val MANAGE_PORT = 7882
        const val VERSION = "1.6"
        private const val OPEN_FIRST = "Open VseeCast on the TV first, so the box can show its confirm screen. Then try again."

        @Volatile private var front: MainActivity? = null

        /**
         * Something Android lets open a new screen: VseeCast while it's showing, or the remote
         * control service. Anything else is silently ignored by Android 10 and newer.
         */
        fun screenContext(): Context? = front ?: RemoteControlService.instance
        private const val PREF_SERVER = "library_server"
        private const val REQUEST_CAPTURE = 1
        private const val REQUEST_SOUND = 2
    }

    /** What the screen is showing. */
    private enum class Mode { IDLE, LIBRARY, CAST, FILE }

    private lateinit var playerView: PlayerView
    private lateinit var idleView: View
    private lateinit var addressView: TextView
    private lateinit var statusView: TextView
    private lateinit var browseButton: Button
    private lateinit var shareButton: Button
    private lateinit var shareInfo: TextView
    private lateinit var libraryView: View
    private lateinit var libTitle: TextView
    private lateinit var libPath: TextView
    private lateinit var libList: ListView

    private var player: ExoPlayer? = null
    private var playerIsLive = false
    private var server: ControlServer? = null
    private var installServer: InstallServer? = null
    private var discovery: DiscoveryResponder? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val io = Executors.newSingleThreadExecutor()

    // Read from the network threads, so keep them volatile.
    @Volatile private var resumed = false
    @Volatile private var mode = Mode.IDLE
    @Volatile private var playing = false
    @Volatile private var currentUrl: String? = null

    // Library browsing state
    private var libraryServer: String? = null
    private var libraryPath = ""
    private var entries: List<LibraryClient.Entry> = emptyList()
    private val lastSelection = HashMap<String, Int>()
    private var loadToken = 0

    private val prefs by lazy { getSharedPreferences("vseecast", Context.MODE_PRIVATE) }

    private val deviceName: String by lazy { ShareService.deviceName() }
    private var shareHeight = 720

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        playerView = findViewById(R.id.player)
        idleView = findViewById(R.id.idle)
        addressView = findViewById(R.id.address)
        statusView = findViewById(R.id.status)
        browseButton = findViewById(R.id.browse)
        shareButton = findViewById(R.id.share)
        shareInfo = findViewById(R.id.shareInfo)
        libraryView = findViewById(R.id.library)
        libTitle = findViewById(R.id.libTitle)
        libPath = findViewById(R.id.libPath)
        libList = findViewById(R.id.libList)

        libraryServer = prefs.getString(PREF_SERVER, null)
        browseButton.setOnClickListener { openLibrary(null) }
        shareButton.setOnClickListener { shareMenu() }
        findViewById<Button>(R.id.watch).setOnClickListener { startActivity(Intent(this, ViewerActivity::class.java)) }
        ShareService.listener = { error ->
            refreshShare()
            if (error != null && !isFinishing) AlertDialog.Builder(this).setMessage(error).setPositiveButton("OK", null).show()
        }
        libList.setOnItemClickListener { _, _, position, _ -> onEntryChosen(position) }

        refreshAddress()
        showIdle("Waiting for your PC…")

        try {
            val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("vseecast").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            // Ethernet-only boxes may not have Wi-Fi; discovery still works.
        }

        server = ControlServer(CONTROL_PORT, object : ControlServer.Callbacks {
            override fun play(url: String): String? {
                if (!resumed) return "VseeCast is not open on the TV. Open it and try again."
                runOnUiThread { startCast(url) }
                return null
            }

            override fun stop() {
                runOnUiThread { if (mode == Mode.CAST) showIdle("Stopped from PC") }
            }

            override fun library(url: String): String? {
                if (!resumed) return "VseeCast is not open on the TV. Open it and try again."
                runOnUiThread { openLibrary(url.trimEnd('/')) }
                return null
            }

            override fun status(): String = statusJson()
        }).also { it.start() }

        discovery = DiscoveryResponder(DISCOVERY_PORT, deviceName, CONTROL_PORT, VERSION).also { it.start() }

        installServer = InstallServer(MANAGE_PORT, { ShareService.pin(this) }, installCallbacks).also {
            try { it.start(); VLog.add("Manage/debug server on :$MANAGE_PORT") }
            catch (e: Exception) { VLog.add("Manage server failed: ${e.message}") }
        }
    }

    // ----------------------------------------------- add apps from PC + debug

    private val installCallbacks = object : InstallServer.Callbacks {
        override fun page(): ByteArray = try {
            assets.open("manage.html").use { it.readBytes() }
        } catch (_: Exception) { "VseeCast manage page missing".toByteArray() }

        override fun info(): String = JSONObject()
            .put("name", deviceName)
            .put("model", Build.MODEL)
            .put("android", Build.VERSION.RELEASE)
            .put("version", VERSION)
            .put("ip", NetUtil.localIpv4() ?: "no network")
            .toString()

        override fun apps(): String {
            val pm = packageManager
            val found = LinkedHashMap<String, String>()
            for (cat in listOf(Intent.CATEGORY_LAUNCHER, Intent.CATEGORY_LEANBACK_LAUNCHER)) {
                val query = Intent(Intent.ACTION_MAIN).addCategory(cat)
                for (ri in pm.queryIntentActivities(query, 0)) {
                    val pkg = ri.activityInfo.packageName
                    if (pkg == packageName) continue
                    found.getOrPut(pkg) { runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg) }
                }
            }
            val arr = JSONArray()
            found.forEach { (pkg, label) -> arr.put(JSONObject().put("pkg", pkg).put("label", label)) }
            return JSONObject().put("apps", arr).toString()
        }

        override fun log(): String = VLog.dump()

        override fun install(name: String, size: Long, input: InputStream): String? = notReady() ?: try {
            VLog.add("Receiving $name (${size / 1_048_576} MB) from PC")
            val installer = packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            runCatching { params.setSize(size) }
            val sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0, size).use { os ->
                    val buf = ByteArray(65536)
                    var left = size
                    while (left > 0) {
                        val r = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (r < 0) throw java.io.IOException("upload cut short")
                        os.write(buf, 0, r)
                        left -= r
                    }
                    session.fsync(os)
                }
                val intent = Intent(this@MainActivity, InstallReceiver::class.java)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val pending = PendingIntent.getBroadcast(this@MainActivity, sessionId, intent, flags)
                session.commit(pending.intentSender)
            }
            VLog.add("Upload done — confirm Install on the box")
            null
        } catch (e: Exception) {
            VLog.add("Install error: ${e.message}")
            "Couldn't start install: ${e.message}"
        }

        override fun open(pkg: String): String? {
            val pm = packageManager
            val launch = (runCatching { pm.getLeanbackLaunchIntentForPackage(pkg) }.getOrNull())
                ?: pm.getLaunchIntentForPackage(pkg)
                ?: return "That app has no launch screen"
            screenContext() ?: return OPEN_FIRST
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runOnUiThread {
                runCatching { (screenContext() ?: this@MainActivity).startActivity(launch); VLog.add("Opened $pkg") }
                    .onFailure { VLog.add("Open failed: ${it.message}") }
            }
            return null
        }

        override fun uninstall(pkg: String): String? {
            if (pkg == packageName) return "VseeCast can't uninstall itself"
            screenContext() ?: return OPEN_FIRST
            val intent = Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runOnUiThread {
                runCatching { (screenContext() ?: this@MainActivity).startActivity(intent); VLog.add("Uninstall prompt: $pkg") }
                    .onFailure { VLog.add("Uninstall failed: ${it.message}") }
            }
            return null
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        front = this
        InstallReceiver.showWaiting()
        refreshAddress()
        refreshShare()
    }

    override fun onPause() {
        resumed = false
        if (front === this) front = null
        super.onPause()
    }

    override fun onStop() {
        // Leaving the app stops playback so audio does not keep going in the background.
        when (mode) {
            Mode.CAST -> showIdle("Waiting for your PC…")
            Mode.FILE -> showLibraryScreen()
            else -> Unit
        }
        stopPlayer()
        super.onStop()
    }

    override fun onDestroy() {
        ShareService.listener = null
        server?.close()
        installServer?.close()
        discovery?.close()
        player?.release()
        player = null
        io.shutdownNow()
        try { multicastLock?.release() } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            when (mode) {
                Mode.CAST -> { stopPlayer(); showIdle("Stopped with the remote"); return true }
                Mode.FILE -> { stopPlayer(); showLibraryScreen(); return true }
                Mode.LIBRARY -> {
                    if (libraryPath.isNotEmpty()) {
                        loadFolder(libraryPath.substringBeforeLast('/', ""))
                    } else {
                        showIdle("Waiting for your PC…")
                    }
                    return true
                }
                Mode.IDLE -> Unit
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    // ------------------------------------------------------------ screens

    private fun showIdle(message: String) {
        mode = Mode.IDLE
        playerView.useController = false
        libraryView.visibility = View.GONE
        idleView.visibility = View.VISIBLE
        statusView.text = message
        browseButton.requestFocus()
    }

    private fun showLibraryScreen() {
        mode = Mode.LIBRARY
        playerView.useController = false
        playerView.hideController()
        idleView.visibility = View.GONE
        libraryView.visibility = View.VISIBLE
        libList.requestFocus()
    }

    // -------------------------------------------------------------- casting

    private fun startCast(url: String) {
        val p = ensurePlayer(live = true)
        mode = Mode.CAST
        currentUrl = url
        playing = false
        playerView.useController = false
        libraryView.visibility = View.GONE
        idleView.visibility = View.VISIBLE
        statusView.text = "Connecting to your PC…"
        p.setMediaItem(MediaItem.fromUri(url))
        p.prepare()
        p.playWhenReady = true
    }

    // -------------------------------------------------------------- library

    /** Opens the library. [url] comes from the PC; null means use the saved or discovered server. */
    private fun openLibrary(url: String?) {
        if (mode == Mode.CAST || mode == Mode.FILE) stopPlayer()
        showLibraryScreen()
        libTitle.text = "PC library"
        libPath.text = "Looking for your PC…"
        setEntries(emptyList())
        val token = ++loadToken
        val saved = libraryServer
        io.execute {
            val found: String? = url
                ?: if (saved != null && LibraryClient.ping(saved)) saved
                else LibraryClient.discover().firstOrNull()?.url
            val name = found?.let { LibraryClient.serverName(it) }
            runOnUiThread {
                if (token != loadToken || mode != Mode.LIBRARY) return@runOnUiThread
                if (found == null) {
                    libPath.text = "No PC library found. On your PC, open VseeCast Sender, choose a folder " +
                        "and click Start sharing, then press OK to try again."
                    setEntries(listOf(LibraryClient.Entry("↻  Try again", "", true, -1)))
                } else {
                    libraryServer = found
                    prefs.edit().putString(PREF_SERVER, found).apply()
                    libTitle.text = name ?: "PC library"
                    lastSelection.clear()
                    loadFolder("")
                }
            }
        }
    }

    private fun loadFolder(path: String) {
        val base = libraryServer ?: return openLibrary(null)
        lastSelection[libraryPath] = libList.selectedItemPosition.coerceAtLeast(0)
        libPath.text = "Loading…"
        val token = ++loadToken
        io.execute {
            val result = try {
                Result.success(LibraryClient.list(base, path))
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                if (token != loadToken || mode != Mode.LIBRARY) return@runOnUiThread
                result.onSuccess { list ->
                    libraryPath = path
                    libPath.text = if (path.isEmpty()) "/" else "/ " + path.replace("/", " / ")
                    if (list.isEmpty()) {
                        setEntries(emptyList())
                        libPath.text = libPath.text.toString() + "   (no videos here)"
                    } else {
                        setEntries(list)
                        val sel = (lastSelection[path] ?: 0).coerceIn(0, list.size - 1)
                        libList.setSelection(sel)
                    }
                    libList.requestFocus()
                }.onFailure { e ->
                    libPath.text = "Can't reach your PC (${e.message}). Is VseeCast Sender still sharing?"
                    setEntries(listOf(LibraryClient.Entry("↻  Try again", "", true, -1)))
                }
            }
        }
    }

    private fun setEntries(list: List<LibraryClient.Entry>) {
        entries = list
        val labels = list.map { e ->
            when {
                e.size < 0 -> e.name
                e.isFolder -> "📁  ${e.name}"
                else -> "▶  ${e.name}    (${LibraryClient.humanSize(e.size)})"
            }
        }
        libList.adapter = ArrayAdapter(this, R.layout.list_item, labels)
    }

    private fun onEntryChosen(position: Int) {
        val entry = entries.getOrNull(position) ?: return
        when {
            entry.size < 0 -> if (libraryServer == null) openLibrary(null) else loadFolder(libraryPath)
            entry.isFolder -> loadFolder(entry.path)
            else -> playFiles(position)
        }
    }

    /** Plays the chosen file, then the rest of the files in the folder. */
    private fun playFiles(position: Int) {
        val base = libraryServer ?: return
        lastSelection[libraryPath] = position
        val files = entries.filter { !it.isFolder && it.size >= 0 }
        val start = files.indexOf(entries[position]).coerceAtLeast(0)
        val items = files.map { f ->
            MediaItem.Builder()
                .setUri(LibraryClient.mediaUrl(base, f.path))
                .setMediaMetadata(MediaMetadata.Builder().setTitle(f.name).build())
                .build()
        }
        val p = ensurePlayer(live = false)
        mode = Mode.FILE
        currentUrl = items[start].localConfiguration?.uri?.toString()
        libraryView.visibility = View.GONE
        idleView.visibility = View.GONE
        playerView.useController = true
        p.setMediaItems(items, start, 0L)
        p.prepare()
        p.playWhenReady = true
        playerView.requestFocus()
        playerView.showController()
    }

    // --------------------------------------------------------------- player

    private fun ensurePlayer(live: Boolean): ExoPlayer {
        player?.let { if (playerIsLive == live) return it }
        player?.release()
        val p = buildPlayer(live)
        player = p
        playerIsLive = live
        playerView.player = p
        return p
    }

    private fun stopPlayer() {
        player?.let {
            it.stop()
            it.clearMediaItems()
        }
        playing = false
        currentUrl = null
    }

    @OptIn(UnstableApi::class)
    private fun buildPlayer(live: Boolean): ExoPlayer {
        // Live casting: tiny buffers to stay close to real time.
        // Library files: normal buffers so Wi-Fi hiccups don't stall the movie.
        val loadControl = if (live) {
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(1000, 4000, 250, 500)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()
        } else {
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(15000, 50000, 1500, 3000)
                .build()
        }
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent("VseeCast/$VERSION")
            .setConnectTimeoutMs(8000)
            .setReadTimeoutMs(20000)
            .setAllowCrossProtocolRedirects(true)
        val sourceFactory = DefaultMediaSourceFactory(
            DefaultDataSource.Factory(this, http),
            DefaultExtractorsFactory()
        )
        return ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(sourceFactory)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(30_000)
            .build()
            .also { p ->
                p.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        when (playbackState) {
                            Player.STATE_READY -> {
                                playing = true
                                if (mode == Mode.CAST) idleView.visibility = View.GONE
                            }
                            Player.STATE_ENDED -> when (mode) {
                                Mode.CAST -> { stopPlayer(); showIdle("Stream ended") }
                                Mode.FILE -> { stopPlayer(); showLibraryScreen() }
                                else -> Unit
                            }
                            else -> Unit
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        val msg = "Playback error: ${error.errorCodeName}"
                        when (mode) {
                            Mode.CAST -> { stopPlayer(); showIdle(msg + "\n" + (error.cause?.message ?: "")) }
                            Mode.FILE -> {
                                stopPlayer()
                                showLibraryScreen()
                                libPath.text = "$msg — this file may use a format the box can't play."
                            }
                            else -> Unit
                        }
                    }
                })
            }
    }

    // ------------------------------------------------------- share this screen

    private fun refreshShare() {
        val on = ShareService.running
        shareButton.text = if (on) "Sharing options" else "Share this screen"
        shareInfo.visibility = if (on) View.VISIBLE else View.GONE
        if (on) {
            shareInfo.text = "Sharing this screen   •   PIN ${ShareService.pin(this)}\n" +
                "Phone or Firestick: open VseeCast, choose Watch my vSeeBox\n" +
                "PC: open http://${NetUtil.localIpv4() ?: "this-device"}:${ShareService.PORT} in Chrome or Edge" +
                if (RemoteControlService.instance == null) "\nRemote control is off — see Sharing options" else ""
        }
    }

    private fun shareMenu() {
        val items = ArrayList<Pair<String, () -> Unit>>()
        if (ShareService.running) {
            items += "Stop sharing" to { ShareService.stop(this) }
            items += "Make a new PIN" to { ShareService.newPin(this); refreshShare() }
        } else {
            items += "Start sharing (720p, recommended)" to { startSharing(720) }
            items += "Start sharing (1080p, needs strong Wi-Fi)" to { startSharing(1080) }
        }
        items += (if (RemoteControlService.instance != null) "Remote control: on" else "Set up remote control") to { remoteHelp() }
        items += "ADB debugging" to { adbHelp() }
        AlertDialog.Builder(this).setTitle("Share this screen")
            .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }.show()
    }

    private fun remoteHelp() {
        AlertDialog.Builder(this).setTitle("Remote control")
            .setMessage("To let your phone, Firestick or PC press buttons on this device, open Accessibility, " +
                "choose VseeCast remote control and turn it on.\n\n" +
                "Only viewers with the PIN can use it, and only while you are sharing.")
            .setPositiveButton("Open settings") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: ActivityNotFoundException) {
                    note("Open the device's Settings yourself and look for Accessibility.")
                }
            }
            .setNegativeButton("Close", null).show()
    }

    /** Null when an install can go ahead. Otherwise explains, and opens the setting that's needed. */
    private fun notReady(): String? {
        val screen = screenContext() ?: return OPEN_FIRST
        if (Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls()) return null
        VLog.add("Install: VseeCast isn't allowed to install apps yet")
        runOnUiThread {
            val own = Uri.parse("package:$packageName")
            for (i in listOf(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, own),
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES), Intent(Settings.ACTION_SECURITY_SETTINGS))) {
                try {
                    screen.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    break
                } catch (e: RuntimeException) {
                    VLog.add("Settings page not available: ${i.action}")
                }
            }
        }
        return "On the box, allow VseeCast to install unknown apps (Settings > Apps > Security > Unknown sources), then send the APK again."
    }

    // ------------------------------------------------------- ADB help

    /** Android doesn't let an app turn ADB on, so this shows its state and opens the right settings. */
    private fun adbHelp() {
        Thread {
            // Is something already listening for network ADB on this device?
            val network = try {
                java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", 5555), 700) }
                true
            } catch (_: Exception) { false }
            runOnUiThread { if (!isFinishing) showAdb(network) }
        }.start()
    }

    private fun showAdb(network: Boolean) {
        fun on(name: String) = Settings.Global.getInt(contentResolver, name, 0) == 1
        val developer = on(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED)
        val adb = on(Settings.Global.ADB_ENABLED)
        val ip = NetUtil.localIpv4() ?: "this-device"
        val status = "Developer options: ${if (developer) "on" else "off"}\n" +
            "USB debugging: ${if (adb) "on" else "off"}\n" +
            "Network debugging (port 5555): ${if (network) "on" else "off"}\n\n"
        val next = when {
            network -> "On your PC, run:\nadb connect $ip:5555\n\nThen choose Allow on this screen. Turn debugging off again when you're finished."
            developer -> "Open Developer options and turn on USB debugging, then Network or Wireless debugging."
            else -> "Open About, select the Build number 7 times, then come back here and open Developer options."
        }
        VLog.add("ADB status: developer=$developer usb=$adb network=$network")
        AlertDialog.Builder(this).setTitle("ADB debugging").setMessage(status + next)
            .setPositiveButton("Developer options") { _, _ -> openSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS) }
            .setNeutralButton("About") { _, _ -> openSettings(Settings.ACTION_DEVICE_INFO_SETTINGS) }
            .setNegativeButton("Close", null).show()
    }

    private fun openSettings(action: String) {
        try {
            startActivity(Intent(action))
        } catch (e: RuntimeException) {
            VLog.add("Settings page not available: $action (${e.javaClass.simpleName})")
            note("This device doesn't offer that settings page. The maker may have removed it.")
        }
    }

    private fun note(text: String) {
        AlertDialog.Builder(this).setMessage(text).setPositiveButton("OK", null).show()
    }

    private fun startSharing(height: Int) {
        shareHeight = height
        if (Build.VERSION.SDK_INT >= 29 &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            // Android files "sound from other apps" under the microphone permission. The mic itself is never used.
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_SOUND)
        } else askCapture()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        // Without the permission, sharing still works but has no sound.
        if (requestCode == REQUEST_SOUND) askCapture()
    }

    private fun askCapture() {
        val m = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val i = if (Build.VERSION.SDK_INT >= 34)
            m.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else m.createScreenCaptureIntent()
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, REQUEST_CAPTURE)
        } catch (_: ActivityNotFoundException) {
            note("This device doesn't have Android's screen sharing feature, so it can't be shared.")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQUEST_CAPTURE && resultCode == RESULT_OK && data != null)
            ShareService.start(this, resultCode, data, shareHeight)
    }

    // ---------------------------------------------------------------- misc

    private fun refreshAddress() {
        val ip = NetUtil.localIpv4()
        addressView.text = if (ip != null)
            "$deviceName  •  $ip\nAdd apps from PC: http://$ip:$MANAGE_PORT   •   PIN ${ShareService.pin(this)}"
        else "$deviceName  •  no network"
    }

    private fun statusJson(): String = JSONObject()
        .put("app", "VseeCast")
        .put("version", VERSION)
        .put("name", deviceName)
        .put("android", Build.VERSION.RELEASE)
        .put("open", resumed)
        .put("state", when (mode) {
            Mode.IDLE -> "idle"
            Mode.LIBRARY -> "library"
            Mode.CAST -> if (playing) "playing" else "connecting"
            Mode.FILE -> if (playing) "playing file" else "loading file"
        })
        .put("url", currentUrl ?: JSONObject.NULL)
        .put("library", libraryServer ?: JSONObject.NULL)
        .toString()
}
