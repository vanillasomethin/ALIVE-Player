package com.alive.player.network

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/** Non-2xx HTTP response. Carries the status code so callers can distinguish
 *  payload rejections (4xx) from transient server/network trouble (5xx). */
class ApiHttpException(val code: Int, message: String, val body: String? = null) : Exception(message) {

    /**
     * True only for a 410 whose body carries the studio's own decommission marker
     * ("error":"Device deleted" — the plan/update-check bodies and the events
     * envelope all embed it). The status code alone is NOT proof the API
     * pronounced this device dead: the studio is fronted by Vercel, which answers
     * bare platform-level 410s (DEPLOYMENT_DELETED / DEPLOYMENT_DISABLED) when a
     * deployment is deleted or a domain is misrouted — wiping on those would
     * factory-unpair every screen in the field over an infra hiccup. Bare 410s
     * must be treated as transient like any other server error.
     */
    val isDecommission: Boolean
        get() = code == 410 && body != null && DECOMMISSION_MARKER.containsMatchIn(body)

    companion object {
        private val DECOMMISSION_MARKER = Regex("\"error\"\\s*:\\s*\"Device deleted\"")

        /** Bodies are kept only for the marker check + diagnostics; a captive
         *  portal's error page can be arbitrarily large, the marker sits in the
         *  first 200 bytes of every real studio response. */
        const val MAX_ERROR_BODY_CHARS = 4096
    }
}

class DeviceApiProvider(
    private val baseUrl: String = com.alive.player.BuildConfig.API_BASE_URL,
) {
    /**
     * Device self-registration. Returns JWT + 6-char pairing code to display on screen.
     *
     * [currentToken] MUST be supplied whenever this device is already paired and is
     * re-claiming after a 401/403. hardwareKey is ANDROID_ID — an identifier printed
     * in the admin console and on the box, not a secret — so the server refuses to
     * mint a token for a paired screen unless the caller proves it already holds one
     * (403 `reclaim_denied`, no state change). An expired token still proves it; the
     * server verifies the signature with ignoreExpiry.
     *
     * Leave it null ONLY for a genuine first-boot claim, where no token exists yet.
     * Omitting it on a re-claim does not degrade gracefully — it fails every time,
     * and each attempt raises an admin alert about a possible stolen hardware key.
     */
    fun claimDevice(
        hardwareKey: String,
        name: String? = null,
        currentToken: String? = null,
    ): ClaimDeviceResponse {
        val payload = JSONObject().put("hardwareKey", hardwareKey)
        if (name != null) payload.put("name", name)
        val resp = postJson("/api/device/claim", payload, currentToken)
        return ClaimDeviceResponse(
            deviceId    = resp.getString("deviceId"),
            token       = resp.getString("token"),
            pairingCode = resp.optString("pairingCode", ""),
        )
    }

    /** Poll until admin confirms the device. Returns true when pairedAt is set. */
    fun checkPairingStatus(deviceToken: String): Boolean {
        val resp = getJson("/api/device/pairing-status", deviceToken)
        return resp.optBoolean("paired", false)
    }

    private fun getJson(path: String, token: String?): JSONObject {
        val url = URL(baseUrl + path)
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        if (!token.isNullOrBlank()) conn.setRequestProperty("Authorization", "Bearer $token")
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText().orEmpty()
        if (code !in 200..299) throw ApiHttpException(code, "GET $path failed ($code): $body", body.take(ApiHttpException.MAX_ERROR_BODY_CHARS))
        return if (body.isBlank()) JSONObject() else JSONObject(body)
    }

    /** Fetch the active schedule for the device. lastPlanHash is stored locally to skip re-processing. */
    fun fetchPlan(deviceToken: String, lastPlanHash: String?): FetchPlanResult {
        val url = URL("$baseUrl/api/device/plan")
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.setRequestProperty("Authorization", "Bearer $deviceToken")
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.connect()
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.readText().orEmpty()
                throw ApiHttpException(code, "fetchPlan failed ($code): $err", err.take(ApiHttpException.MAX_ERROR_BODY_CHARS))
            }
            val body = conn.inputStream.bufferedReader().readText()
            val root = JSONObject(body)
            val planHash = root.optString("planHash", null)
            // Not part of planHash: an orientation/config-only admin change shouldn't force
            // a content re-download, but must still be read on every poll (including the
            // notModified short-circuit below).
            val orientation = root.optString("orientation", null)
            val soundAdMuted = root.optBoolean("soundAdMuted", false)
            val preferredRendition = root.optString("preferredRendition", null)
            val offerRailJson = root.optJSONObject("offerRail")?.toString()
            val radioJson = root.optJSONObject("radio")?.toString()
            val config = root.optJSONObject("config")?.let {
                PlayerConfig(
                    retryIntervalMs = if (it.has("retryIntervalMs")) it.getLong("retryIntervalMs") else null,
                    transitionDurationMs = if (it.has("transitionDurationMs")) it.getLong("transitionDurationMs") else null,
                    kioskKeyLockEnabled = if (it.has("kioskKeyLockEnabled")) it.getBoolean("kioskKeyLockEnabled") else null,
                    downloadConnectTimeoutMs = if (it.has("downloadConnectTimeoutMs")) it.getInt("downloadConnectTimeoutMs") else null,
                    downloadReadTimeoutMs = if (it.has("downloadReadTimeoutMs")) it.getInt("downloadReadTimeoutMs") else null,
                )
            }
            if (planHash != null && planHash == lastPlanHash) {
                return FetchPlanResult(
                    rawJson = null,
                    planHash = planHash,
                    scheduleId = null,
                    items = emptyList(),
                    timeline = emptyList(),
                    notModified = true,
                    orientation = orientation,
                    config = config,
                    soundAdMuted = soundAdMuted,
                    preferredRendition = preferredRendition,
                    offerRailJson = offerRailJson,
                    radioJson = radioJson,
                )
            }
            fun parseItems(arr: JSONArray) = (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                StudioPlanItem(
                    contentId = o.getString("contentId"),
                    objectKey = o.getString("objectKey"),
                    url = o.getString("url"),
                    md5 = o.getString("md5"),
                    type = o.getString("type"),
                    durationMs = o.getLong("durationMs"),
                    order = o.getInt("order"),
                    hevcUrl = o.optString("hevcUrl", null),
                    hevcMd5 = o.optString("hevcMd5", null),
                    baselineUrl = o.optString("baselineUrl", null),
                    baselineMd5 = o.optString("baselineMd5", null),
                    audioUrl = o.optString("audioUrl", null)?.takeIf { it.isNotBlank() },
                    audioMd5 = o.optString("audioMd5", null)?.takeIf { it.isNotBlank() },
                )
            }
            val items = parseItems(root.optJSONArray("items") ?: JSONArray())
            val fallbackItems = parseItems(root.optJSONArray("fallback") ?: JSONArray())
            val timelineArr = root.optJSONArray("timeline") ?: JSONArray()
            val timeline = (0 until timelineArr.length()).map { i ->
                val o = timelineArr.getJSONObject(i)
                StudioTimelineSlot(
                    scheduleId = o.getString("scheduleId"),
                    priority = o.getInt("priority"),
                    startAt = o.getString("startAt"),
                    endAt = o.getString("endAt"),
                    playlistId = o.optString("playlistId", null),
                    name = o.optString("name", null),
                )
            }
            FetchPlanResult(
                rawJson = body,
                planHash = planHash,
                scheduleId = root.optString("scheduleId", null),
                items = items,
                timeline = timeline,
                notModified = false,
                orientation = orientation,
                config = config,
                fallbackItems = fallbackItems,
                soundAdMuted = soundAdMuted,
                preferredRendition = preferredRendition,
                    offerRailJson = offerRailJson,
                    radioJson = radioJson,
            )
        } finally {
            conn.disconnect()
        }
    }

    fun uploadEvents(deviceToken: String, events: List<PopEventPayload>) {
        val arr = JSONArray()
        for (e in events) {
            val o = JSONObject()
                .put("id", e.id)
                .put("mediaId", e.mediaId)
                .put("startedAt", e.startedAt)
                .put("endedAt", e.endedAt)
                .put("durationMs", e.durationMs)
            if (e.scheduleId != null) o.put("scheduleId", e.scheduleId)
            if (e.slotPosition != null) {
                o.put("slotPosition", e.slotPosition)
                o.put("isFiller", e.isFiller)
            }
            arr.put(o)
        }
        postJson("/api/device/events", JSONObject().put("events", arr), deviceToken)
    }

    /**
     * Server heartbeat. There is no dedicated ping route — the events endpoint
     * accepts an empty batch with telemetry and updates lastSeen/status=ONLINE.
     * Throws on failure so callers (HeartbeatWorker) can retry.
     */
    fun sendHeartbeat(
        deviceToken: String,
        freeStorageMb: Long? = null,
        playbackAliveMs: Long? = null,
        lastStallReason: String? = null,
        lastStallMs: Long? = null,
        incidents: List<IncidentPayload> = emptyList(),
        remote: com.alive.player.remote.RemoteAccess.Status? = null,
        volumePct: Int? = null,
        hardware: JSONObject? = null,
    ) {
        val telemetry = JSONObject()
            .put("appVersion", com.alive.player.BuildConfig.VERSION_NAME)
            .put("androidVersion", android.os.Build.VERSION.RELEASE ?: "")
        if (freeStorageMb != null) telemetry.put("freeStorageMb", freeStorageMb)
        // Outage forensics. When a screen goes dark, plays and heartbeats stop together
        // whether the power was cut, the network dropped, or the player exited — the
        // server cannot tell those apart, so answering "did it lose power?" has meant
        // sending someone to the site. Uptime settles it on the first heartbeat after
        // recovery: a boot inside the outage window means power was lost, an uptime
        // spanning the window means the device stayed on and something else broke.
        // elapsedRealtime counts deep sleep, so it is true time-since-boot rather than
        // awake time, and needs no permission. The server stores the derived boot
        // instant (Device.bootedAt) — a stored uptime would be stale on arrival.
        telemetry.put("uptimeMs", android.os.SystemClock.elapsedRealtime())
        // Second half of the same question: uptimeMs says whether the BOX restarted,
        // this says whether the APP did. Both are needed, because the three outage
        // causes are only separable together:
        //   box rebooted                  -> power was cut (or it was restarted)
        //   box up, app restarted         -> the player died (crash / force-stop)
        //   box up, app up the whole time -> only the link broke; nothing here failed
        // Without this the last two are indistinguishable: playbackAliveMs cannot serve
        // as the discriminator because playback resumes on recovery and refreshes it to
        // "now" in BOTH cases, so an app that died looks exactly like one that never did.
        // Process start is measured on the same elapsedRealtime clock as uptimeMs, so the
        // two are directly comparable; getStartElapsedRealtime is API 24+ (minSdk 26).
        telemetry.put(
            "appUptimeMs",
            android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime(),
        )
        // Freeze diagnostics: a frozen screen still heartbeats, so lastSeen alone can't
        // detect it. playbackAliveMs is the last time content actually advanced.
        if (playbackAliveMs != null && playbackAliveMs > 0) telemetry.put("playbackAliveMs", playbackAliveMs)
        if (!lastStallReason.isNullOrBlank()) telemetry.put("lastStallReason", lastStallReason)
        if (lastStallMs != null && lastStallMs > 0) telemetry.put("lastStallMs", lastStallMs)
        // Remote access (Admin → Screens → Remote): ADB state and the Tailscale address
        // the console turns into an `adb connect` line, plus the TV's media volume.
        if (remote != null) {
            telemetry.put("adbEnabled", remote.adbEnabled)
            remote.adbPort?.let { telemetry.put("adbPort", it) }
            remote.tailscaleIp?.let { telemetry.put("tailscaleIp", it) }
            telemetry.put("adbCanEnable", remote.canEnableAdb)
        }
        if (volumePct != null) telemetry.put("volumePct", volumePct)
        // What this TV is (make, model, chip, RAM, storage, decoders): Admin → Screens.
        if (hardware != null) telemetry.put("hardware", hardware)
        val payload = JSONObject()
            .put("events", JSONArray())
            .put("telemetry", telemetry)
        if (incidents.isNotEmpty()) {
            val arr = JSONArray()
            for (inc in incidents) {
                arr.put(
                    JSONObject()
                        .put("type", inc.type)
                        .put("atMs", inc.atMs)
                        .apply { if (inc.metadata != null) put("metadata", inc.metadata) }
                )
            }
            payload.put("incidents", arr)
        }
        postJson("/api/device/events", payload, deviceToken)
    }

    /** One JPEG of the playback window, answering an admin `screenshot` command. */
    fun uploadScreenshot(deviceToken: String, jpeg: ByteArray) {
        val conn = URL("$baseUrl/api/device/screenshot").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "image/jpeg")
        conn.setRequestProperty("Authorization", "Bearer $deviceToken")
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.doOutput = true
        conn.setFixedLengthStreamingMode(jpeg.size)
        conn.outputStream.use { it.write(jpeg) }
        val code = conn.responseCode
        if (code !in 200..299) throw ApiHttpException(code, "POST /api/device/screenshot failed ($code)", "")
    }

    fun updateFcmToken(deviceToken: String, fcmToken: String) {
        postJson("/api/device/fcm-token", JSONObject().put("fcmToken", fcmToken), deviceToken)
    }

    /** Returns null if no release is configured server-side. */
    fun checkForUpdate(deviceToken: String): UpdateInfo? {
        val resp = getJson("/api/device/update-check", deviceToken)
        if (!resp.optBoolean("updateAvailable", false)) return null
        return UpdateInfo(
            versionCode = resp.getInt("versionCode"),
            versionName = resp.optString("versionName", null),
            apkUrl      = resp.getString("apkUrl"),
            sha256      = resp.getString("sha256"),
        )
    }

    private fun postJson(path: String, payload: JSONObject, token: String?): JSONObject {
        val url = URL(baseUrl + path)
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "application/json")
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        if (!token.isNullOrBlank()) conn.setRequestProperty("Authorization", "Bearer $token")
        conn.doOutput = true
        conn.outputStream.use { it.write(payload.toString().toByteArray(StandardCharsets.UTF_8)) }
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText().orEmpty()
        if (code !in 200..299) throw ApiHttpException(code, "POST $path failed ($code): $body", body.take(ApiHttpException.MAX_ERROR_BODY_CHARS))
        return if (body.isBlank()) JSONObject() else JSONObject(body)
    }
}
