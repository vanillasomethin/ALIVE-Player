package com.alive.player.radio

import org.json.JSONObject

/** One track in the in-store radio rotation (studio plan `radio.tracks`). */
data class RadioTrack(val id: String, val url: String, val sha: String, val ext: String)

/** The shop's radio, as the plan sends it. [windows] are minutes since midnight in India time
 *  (from inclusive, to exclusive); empty means all day. */
data class RadioConfig(val volume: Float, val windows: List<Pair<Int, Int>>, val tracks: List<RadioTrack>) {
    /** Changes only when the files to hold on disk change, so a volume or window edit never
     *  rebuilds the playlist. */
    val signature: String get() = tracks.joinToString("|") { "${it.id}:${it.sha}" }
}

/**
 * The decisions radio makes, kept free of Android so they can be unit tested on the JVM.
 * Mirrors studio src/lib/radio.ts: the server already drops unlicensed and inactive tracks,
 * clamps the volume and validates the windows; this repeats the volume ceiling so a bad plan
 * can never make a shop loud.
 */
object RadioPolicy {
    const val MAX_VOLUME_PERCENT = 70

    fun parse(json: String?): RadioConfig? {
        if (json.isNullOrBlank()) return null
        return try {
            val o = JSONObject(json)
            val arr = o.optJSONArray("tracks") ?: return null
            val tracks = (0 until arr.length()).mapNotNull { i ->
                val t = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = t.optString("id", "")
                val url = t.optString("url", "")
                val sha = t.optString("md5", "")
                val ext = t.optString("ext", "mp3")
                if (id.isEmpty() || url.isEmpty() || sha.isEmpty()) null else RadioTrack(id, url, sha, ext)
            }
            if (tracks.isEmpty()) return null
            val ws = o.optJSONArray("windows")
            val windows = if (ws == null) emptyList() else (0 until ws.length()).mapNotNull { i ->
                val w = ws.optJSONObject(i) ?: return@mapNotNull null
                val start = minutes(w.optString("from", "")) ?: return@mapNotNull null
                val end = minutes(w.optString("to", "")) ?: return@mapNotNull null
                if (end > start) Pair(start, end) else null
            }
            // Windows were asked for but none is readable: stay silent. Treating that as
            // "all day" would play radio at hours nobody chose.
            if (ws != null && ws.length() > 0 && windows.isEmpty()) return null
            RadioConfig(volumeFor(o.optInt("volume", 35)), windows, tracks)
        } catch (_: Exception) {
            null
        }
    }

    fun volumeFor(percent: Int): Float = percent.coerceIn(0, MAX_VOLUME_PERCENT) / 100f

    /** Radio plays when there is a config, the moment is inside a window (or there are none),
     *  and no item is being heard: the Sound Ad always has the speaker to itself. */
    fun shouldPlay(cfg: RadioConfig?, minuteOfDayIst: Int, itemHeard: Boolean): Boolean {
        if (cfg == null || itemHeard || cfg.volume <= 0f) return false
        return cfg.windows.isEmpty() || cfg.windows.any { minuteOfDayIst >= it.first && minuteOfDayIst < it.second }
    }

    private fun minutes(t: String): Int? {
        val m = Regex("^([01]\\d|2[0-3]):([0-5]\\d)$").find(t) ?: return null
        return m.groupValues[1].toInt() * 60 + m.groupValues[2].toInt()
    }
}
