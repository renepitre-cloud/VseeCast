// VseeCast — taught channels, recording timers, and what the PC recorder should be doing.
// The box keeps the plan and changes the channel; VseeCast Sender on the PC saves the video.
// Copyright (c) 2026 RPautomation
package com.rpautomation.vseecast

import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

class RecordPlanner(
    saved: String?,
    private val box: Box,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleep: (Long) -> Unit = Thread::sleep
) {
    /** The device being controlled. Actions return null on success or a message. */
    interface Box {
        fun launch(app: String): String?
        fun key(k: String): String?
        fun tap(x: Float, y: Float): String?
        fun text(s: String): String?
        fun keepAwake(on: Boolean)
        fun save(json: String)
    }

    private companion object {
        const val EARLY_MS = 60_000L         // change channel and start a minute early
        const val RETRY_MS = 15_000L
        const val RECORDER_LOST_MS = 12_000L
        const val DAY_MS = 86_400_000L
        const val MAX_ITEMS = 200
        const val MAX_STEPS = 300
        const val MAX_MANUAL_MS = 6 * 3_600_000L
    }

    class Bad(message: String) : Exception(message)

    private val channels = LinkedHashMap<String, JSONObject>()
    private val timers = LinkedHashMap<String, JSONObject>()
    private val history = ArrayList<JSONObject>()
    private var counter = 0L

    private class Recording(val id: String, val title: String, val since: Long, val until: Long)
    private var recording: Recording? = null
    private var recorder = JSONObject()
    private var recorderSeen = 0L

    private val done = HashSet<String>()               // timer occurrences already started
    private val problems = HashMap<String, String>()   // occurrence -> why it hasn't started
    private var retryAt = 0L
    private var tuning: String? = null

    init {
        try {
            val o = JSONObject(saved ?: "{}")
            counter = o.optLong("counter")
            o.optJSONArray("channels")?.each { channels[it.getString("id")] = it }
            o.optJSONArray("timers")?.each { timers[it.getString("id")] = it }
            o.optJSONArray("history")?.each { history += it }
        } catch (_: Exception) {
            // Unreadable plan: start empty.
        }
    }

    private inline fun JSONArray.each(f: (JSONObject) -> Unit) { for (i in 0 until length()) f(getJSONObject(i)) }

    private fun persist() = box.save(JSONObject().put("counter", counter)
        .put("channels", JSONArray(channels.values.toList())).put("timers", JSONArray(timers.values.toList()))
        .put("history", JSONArray(history.toList())).toString())

    private fun note(title: String, text: String) {
        history.add(0, JSONObject().put("at", clock()).put("title", title).put("text", text))
        while (history.size > 20) history.removeAt(history.size - 1)
        persist()
    }

    // ------------------------------------------------------------ editing

    @Synchronized
    fun saveChannel(o: JSONObject) {
        val name = o.optString("name").trim().take(60)
        if (name.isEmpty()) throw Bad("Give the channel a name.")
        val app = o.optString("app").take(200)
        if (app.isEmpty()) throw Bad("Choose the TV app.")
        val steps = o.optJSONArray("steps") ?: JSONArray()
        if (steps.length() > MAX_STEPS) throw Bad("That's too many steps. Try a shorter way to the channel.")
        val clean = JSONArray()
        steps.each { s ->
            val c = JSONObject().put("wait", s.optLong("wait", 1000).coerceIn(0, 60_000))
            when {
                s.has("k") -> c.put("k", s.getString("k").take(20))
                s.has("x") -> c.put("x", s.getDouble("x").coerceIn(0.0, 1.0)).put("y", s.getDouble("y").coerceIn(0.0, 1.0))
                s.has("t") -> c.put("t", s.getString("t").take(500))
                else -> throw Bad("Unknown step")
            }
            clean.put(c)
        }
        if (channels.size >= MAX_ITEMS) throw Bad("The channel list is full.")
        val id = "c${++counter}"
        channels[id] = JSONObject().put("id", id).put("name", name).put("app", app)
            .put("appName", o.optString("appName").take(80)).put("steps", clean)
        persist()
    }

    @Synchronized
    fun saveTimer(o: JSONObject) {
        val channel = o.optString("channel")
        if (channel.isNotEmpty() && channel !in channels) throw Bad("That channel no longer exists.")
        val start = o.optString("start")
        val stop = o.optString("stop")
        if (minutes(start) == null || minutes(stop) == null) throw Bad("Set a start and stop time.")
        if (start == stop) throw Bad("The stop time must be different from the start time.")
        val days = o.optJSONArray("days") ?: JSONArray()
        for (i in 0 until days.length()) if (days.getInt(i) !in 0..6) throw Bad("Bad day")
        val date = o.optString("date")
        if (days.length() == 0 && !Regex("""\d{4}-\d{2}-\d{2}""").matches(date)) throw Bad("Pick a date or the days to repeat.")
        if (timers.size >= MAX_ITEMS) throw Bad("The timer list is full.")
        val name = o.optString("title").trim().take(80)
            .ifEmpty { channels[channel]?.optString("name") ?: "Recording" }
        val id = "t${counter + 1}"
        val t = JSONObject().put("id", id).put("title", name).put("channel", channel)
            .put("start", start).put("stop", stop).put("days", days).put("date", if (days.length() == 0) date else "")
        val next = nextStart(t) ?: throw Bad("That time has already passed.")
        check(next > 0)
        counter++
        timers[id] = t
        persist()
    }

    @Synchronized
    fun delete(id: String) {
        if (timers.values.any { it.optString("channel") == id }) throw Bad("Delete the timers that use this channel first.")
        channels.remove(id)
        timers.remove(id)
        persist()
    }

    // ------------------------------------------------------------ time

    private fun minutes(s: String): Int? {
        val m = Regex("""(\d{2}):(\d{2})""").matchEntire(s) ?: return null
        val h = m.groupValues[1].toInt()
        val n = m.groupValues[2].toInt()
        return if (h < 24 && n < 60) h * 60 + n else null
    }

    private class Slot(val key: String, val start: Long, val stop: Long)

    /** The timer's showing on the day [offset] days from today, in the box's own time zone. */
    private fun slot(t: JSONObject, offset: Int): Slot? {
        val c = Calendar.getInstance().apply { timeInMillis = clock(); add(Calendar.DAY_OF_MONTH, offset) }
        val date = "%04d-%02d-%02d".format(java.util.Locale.US, c[Calendar.YEAR], c[Calendar.MONTH] + 1, c[Calendar.DAY_OF_MONTH])
        val days = t.getJSONArray("days")
        val on = if (days.length() == 0) t.getString("date") == date
            else (0 until days.length()).any { days.getInt(it) == c[Calendar.DAY_OF_WEEK] - 1 }
        if (!on) return null
        fun at(m: Int, plusDays: Int) = (c.clone() as Calendar).apply {
            add(Calendar.DAY_OF_MONTH, plusDays)
            set(Calendar.HOUR_OF_DAY, m / 60); set(Calendar.MINUTE, m % 60); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val a = minutes(t.getString("start"))!!
        val b = minutes(t.getString("stop"))!!
        return Slot(t.getString("id") + " " + date, at(a, 0), at(b, if (b <= a) 1 else 0))
    }

    private fun nextStart(t: JSONObject): Long? {
        val now = clock()
        if (t.getJSONArray("days").length() == 0) {
            // One date, possibly far ahead.
            val (y, m, d) = t.getString("date").split("-").map { it.toInt() }
            val day = Calendar.getInstance().apply { clear(); set(y, m - 1, d, 12, 0) }.timeInMillis
            val today = Calendar.getInstance().apply { timeInMillis = now; set(Calendar.HOUR_OF_DAY, 12); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0) }.timeInMillis
            val s = slot(t, Math.round((day - today) / DAY_MS.toDouble()).toInt()) ?: return null
            return if (s.stop > now) s.start else null
        }
        return (-1..7).mapNotNull { slot(t, it) }.firstOrNull { it.stop > now && it.key !in done }?.start
    }

    // ------------------------------------------------------------ recording

    private fun recorderReady() = clock() - recorderSeen < RECORDER_LOST_MS

    private val noRecorder = "The PC isn't connected. Open VseeCast Sender on your PC and enter the PIN there."

    @Synchronized
    fun recordNow(on: Boolean, title: String) {
        if (!on) { finish(); return }
        if (recording != null) return
        if (!recorderReady()) throw Bad(noRecorder)
        begin(title.trim().take(80).ifEmpty { "Recording" }, clock() + MAX_MANUAL_MS)
    }

    private fun begin(title: String, until: Long) {
        recording = Recording("r${++counter}", title, clock(), until)
        persist()
        box.keepAwake(true)
    }

    private fun finish() {
        if (recording == null) return
        recording = null
        box.keepAwake(false)
    }

    /** Called by the PC every couple of seconds. The answer says what it should be recording. */
    @Synchronized
    fun recorderReport(o: JSONObject): JSONObject {
        recorder = o
        recorderSeen = clock()
        o.optJSONObject("finished")?.let { f -> note(f.optString("title"), f.optString("text")) }
        val r = recording
        return JSONObject()
            .put("record", if (r == null) JSONObject.NULL else JSONObject().put("id", r.id).put("title", r.title))
            .put("timers", timers.size)
    }

    /** Call about once a second. Blocks while a channel is being changed. */
    fun tick() {
        val now = clock()
        val due = synchronized(this) {
            recording?.let { if (now >= it.until) finish() }
            var found: Pair<JSONObject, Slot>? = null
            for (t in timers.values.toList()) {
                for (off in -1..0) {
                    val s = slot(t, off) ?: continue
                    if (s.key in done) continue
                    if (now >= s.stop) {
                        problems.remove(s.key)?.let { note(t.getString("title"), "Missed. $it"); done += s.key }
                    } else if (now >= s.start - EARLY_MS && found == null) found = t to s
                }
                if (t.getJSONArray("days").length() == 0 && nextStart(t) == null) { timers.remove(t.getString("id")); persist() }
            }
            val (t, s) = found ?: return
            if (recording != null) { problems[s.key] = "Another recording was still running."; return }
            if (now < retryAt) return
            retryAt = now + RETRY_MS
            if (!recorderReady()) { problems[s.key] = noRecorder; return }
            found!!
        }
        val (t, s) = due
        val error = t.getString("channel").let { if (it.isEmpty()) null else tune(it) }
        synchronized(this) {
            if (error != null) { problems[s.key] = error; return }
            if (t.getString("id") !in timers || recording != null) return
            problems.remove(s.key)
            done += s.key
            retryAt = 0
            begin(t.getString("title"), s.stop)
        }
    }

    /** Opens the channel's app from the start and repeats the taught steps. Blocks. */
    fun tune(id: String): String? {
        val c = synchronized(this) {
            if (tuning != null) return "The box is already changing channel."
            val c = channels[id] ?: return "That channel no longer exists."
            tuning = c.getString("name")
            c
        }
        box.keepAwake(true)
        try {
            sleep(1500)                                        // give a sleeping TV time to wake
            box.launch(c.getString("app"))?.let { return it }
            sleep(4000)                                        // apps start slower some days than others
            val steps = c.getJSONArray("steps")
            for (i in 0 until steps.length()) {
                val s = steps.getJSONObject(i)
                sleep(s.getLong("wait").coerceAtLeast(500) + 250)
                val e = when {
                    s.has("k") -> box.key(s.getString("k"))
                    s.has("x") -> box.tap(s.getDouble("x").toFloat(), s.getDouble("y").toFloat())
                    else -> box.text(s.getString("t"))
                }
                if (e != null) return e
            }
            sleep(2000)
            return null
        } finally {
            synchronized(this) {
                tuning = null
                if (recording == null) box.keepAwake(false)
            }
        }
    }

    @Synchronized
    fun state(): JSONObject {
        val now = clock()
        val list = timers.values.map { t ->
            JSONObject(t.toString()).put("next", nextStart(t) ?: 0)
                .put("problem", problems.entries.firstOrNull { it.key.startsWith(t.getString("id") + " ") }?.value ?: "")
        }.sortedBy { it.getLong("next") }
        return JSONObject()
            .put("now", now)
            .put("zoneOffset", java.util.TimeZone.getDefault().getOffset(now) / 60_000)
            .put("channels", JSONArray(channels.values.map {
                JSONObject().put("id", it.getString("id")).put("name", it.getString("name")).put("appName", it.optString("appName"))
            }))
            .put("timers", JSONArray(list))
            .put("history", JSONArray(history.toList()))
            .put("tuning", tuning ?: "")
            .put("pc", recorderReady())
            .put("recorder", recorder)
            .put("recording", recording?.let { JSONObject().put("title", it.title).put("since", it.since).put("until", it.until) } ?: JSONObject.NULL)
    }
}
