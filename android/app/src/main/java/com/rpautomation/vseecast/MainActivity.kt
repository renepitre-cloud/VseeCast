// VseeCast — Android TV receiver
// Copyright (c) 2026 RPautomation
package com.rpautomation.vseecast

import android.app.Activity
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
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
import org.json.JSONObject
import java.util.concurrent.Executors

class MainActivity : Activity() {

    companion object {
        const val CONTROL_PORT = 7878
        const val DISCOVERY_PORT = 7879
        const val VERSION = "1.1"
        private const val PREF_SERVER = "library_server"
    }

    /** What the screen is showing. */
    private enum class Mode { IDLE, LIBRARY, CAST, FILE }

    private lateinit var playerView: PlayerView
    private lateinit var idleView: View
    private lateinit var addressView: TextView
    private lateinit var statusView: TextView
    private lateinit var browseButton: Button
    private lateinit var libraryView: View
    private lateinit var libTitle: TextView
    private lateinit var libPath: TextView
    private lateinit var libList: ListView

    private var player: ExoPlayer? = null
    private var playerIsLive = false
    private var server: ControlServer? = null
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

    private val deviceName: String by lazy {
        val maker = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
        val model = Build.MODEL
        if (model.startsWith(maker, ignoreCase = true)) model else "$maker $model"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        playerView = findViewById(R.id.player)
        idleView = findViewById(R.id.idle)
        addressView = findViewById(R.id.address)
        statusView = findViewById(R.id.status)
        browseButton = findViewById(R.id.browse)
        libraryView = findViewById(R.id.library)
        libTitle = findViewById(R.id.libTitle)
        libPath = findViewById(R.id.libPath)
        libList = findViewById(R.id.libList)

        libraryServer = prefs.getString(PREF_SERVER, null)
        browseButton.setOnClickListener { openLibrary(null) }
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
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        refreshAddress()
    }

    override fun onPause() {
        resumed = false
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
        server?.close()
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

    // ---------------------------------------------------------------- misc

    private fun refreshAddress() {
        val ip = NetUtil.localIpv4()
        addressView.text = if (ip != null) "$deviceName  •  $ip" else "$deviceName  •  no network"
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
