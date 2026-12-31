package com.github.mikeseger.wvclock

import android.content.Context
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Lightweight HTTP server that:
 *  - serves the web/ assets bundled into the APK,
 *  - injects a remote-bridge.js into index.html so the configuration UI
 *    on any client (the on-device WebView + any remote browser) shares
 *    state via /api/state + SSE /api/events.
 */
class ClockServer(
    private val context: Context,
    private val port: Int,
    private val lanUrlProvider: () -> String?,
    private val batteryLevelProvider: () -> Int = { -1 },
    private val batteryMilliWattsProvider: () -> Int = { -1 },
    private val macAddressProvider: () -> String? = { null },
    private val wifiLockHeldProvider: () -> Boolean = { false }
) : NanoHTTPD(port) {

    // Last-known persisted state (mirrors localStorage keys that begin with screenClock_).
    val state = ConcurrentHashMap<String, String>()

    private val perClientUiKeys = setOf(
        "screenClock_selectedTab",
        "screenClock_menuPosition",
        "screenClock_menuOpen"
    )

    private val perDeviceKeys = setOf(
        "screenClock_batteryAutomation",
        "screenClock_batterySettings",
        "screenClock_presenceSettings",
        "screenClock_presenceNativeStatus"
    )

    // Open SSE subscribers.
    private val sseClients = CopyOnWriteArrayList<SseClient>()

    // Background scheduler for SSE heartbeats.
    private val heartbeat = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "wv-clock-sse-heartbeat").apply { isDaemon = true }
    }

    // Network discovery / clock synchronization states
    // Persisted across restarts so that other devices don't see a new peer entry
    // every time this app is redeployed or restarted.
    private val serverId: String = run {
        val prefs = context.getSharedPreferences("wv_clock_server", android.content.Context.MODE_PRIVATE)
        prefs.getString("server_id", null) ?: java.util.UUID.randomUUID().toString().also { newId ->
            prefs.edit().putString("server_id", newId).apply()
        }
    }
    private val discoveredClocks = ConcurrentHashMap<String, DiscoveredClock>()

    private data class DiscoveredClock(
        val id: String,
        val name: String,
        val url: String,
        val lastSeen: Long,
        val battery: Int = -1,
        val milliWatts: Int = -1,
        val isAsleep: Boolean = false,
        val ipAddress: String = "",
        val macAddress: String = ""
    )

    private var udpSocket: DatagramSocket? = null
    private var udpReceiverThread: Thread? = null
    private val udpSenderExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "wv-clock-udp-sender").apply { isDaemon = true }
    }

    @Volatile
    var calculatedOffsetMs: Long = 0
        private set(value) {
            val changed = field != value
            field = value
            if (changed) {
                onOffsetChangedListener?.invoke(value)
            }
        }

    var onOffsetChangedListener: ((Long) -> Unit)? = null
    var onWakeRequestedListener: (() -> Unit)? = null
    var onSleepRequestedListener: (() -> Unit)? = null
    var onStateChangedListener: ((String, String?) -> Unit)? = null

    @Volatile
    var isScreenAsleep: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                activityEvents.add(ActivityEvent(System.currentTimeMillis(), !value, ActivityType.SCREEN))
                trimActivityEvents()
                saveActivityEventsAsync()
                broadcastClocksUpdate()
            }
        }

    private var p2pSocket: DatagramSocket? = null
    private var p2pThread: Thread? = null

    private data class BatteryPoint(val timestampMs: Long, val batteryPct: Int)
    private data class ThresholdPoint(val timestampMs: Long, val thresholdOnPct: Int, val thresholdOffPct: Int)
    private data class SwitchStatePoint(val timestampMs: Long, val on: Int)
    private data class BatterySettings(
        val enabled: Boolean,
        val switchIp: String,
        val thresholdOnPct: Int,
        val thresholdOffPct: Int
    )

    private val batteryBucketMs = 10L * 60 * 1000
    private val batteryRetentionMs = 8L * 24 * 60 * 60 * 1000
    private val batteryMaxPoints = (batteryRetentionMs / batteryBucketMs).toInt()
    private val minAutomationActionIntervalMs = 5L * 60 * 1000
    private val batteryHistory = java.util.concurrent.CopyOnWriteArrayList<BatteryPoint>()
    private val thresholdHistory = java.util.concurrent.CopyOnWriteArrayList<ThresholdPoint>()
    private val switchStateHistory = java.util.concurrent.CopyOnWriteArrayList<SwitchStatePoint>()
    private val batteryFile = java.io.File(context.filesDir, "battery_events.json")
    private val thresholdFile = java.io.File(context.filesDir, "battery_threshold_events.json")
    private val switchStateFile = java.io.File(context.filesDir, "battery_switch_events.json")
    private val batteryAutomationFile = java.io.File(context.filesDir, "battery_automation_config.json")
    @Volatile private var lastBatterySampleBucketMs = 0L
    @Volatile private var lastAutomationActionAtMs = 0L
    @Volatile private var lastAutomationAction = ""

    // Tasmota switch dead-man's-switch safety timer (seconds). Every OFF heartbeat
    // sets RuleTimer1 to this value; the switch reverts to ON if no heartbeat
    // arrives within this window (see Rule1 configured on the Tasmota device).
    private val safetyTimerSec = 900

    private val automationLogger = AutomationLogger()
    @Volatile private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null

    private val serverStartMs = System.currentTimeMillis()
    private val activityEvents = java.util.concurrent.CopyOnWriteArrayList<ActivityEvent>()
    private val activityFile = java.io.File(context.filesDir, "activity_events.json")

    private var lastNtpSyncTime = 0L
    private var lastP2pSyncTime = 0L
    private val syncExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "wv-clock-dynamic-sync").apply { isDaemon = true }
    }

    private fun clearThresholdHistoryForFreshInstallIfNeeded() {
        try {
            val pm = context.packageManager
            val pkgName = context.packageName
            val packageInfo = pm.getPackageInfo(pkgName, 0)
            val installMarker = packageInfo.lastUpdateTime

            val prefs = context.getSharedPreferences("wv_clock_server", android.content.Context.MODE_PRIVATE)
            val lastSeenMarker = prefs.getLong(PREF_KEY_LAST_INSTALL_MARKER, -1L)
            if (lastSeenMarker == installMarker) return

            thresholdHistory.clear()
            try {
                if (thresholdFile.exists()) thresholdFile.delete()
            } catch (_: Exception) {}
            prefs.edit().putLong(PREF_KEY_LAST_INSTALL_MARKER, installMarker).apply()
            Log.i(TAG, "Threshold history cleared after app update/install marker change")
        } catch (e: Exception) {
            Log.w(TAG, "Could not evaluate install/update marker for threshold cleanup", e)
        }
    }

    private fun publicStateSnapshot(): JSONObject {
        val snapshot = JSONObject(state as Map<*, *>)
        for (key in perClientUiKeys + perDeviceKeys) {
            snapshot.remove(key)
        }
        val rawState = snapshot.optString("screenClock_state", "")
        if (rawState.isNotBlank()) {
            try {
                val parsed = JSONObject(rawState)
                parsed.remove("batterySettings")
                parsed.remove("presenceSettings")
                snapshot.put("screenClock_state", parsed.toString())
            } catch (_: Exception) {
            }
        }
        return snapshot
    }

    init {
        clearThresholdHistoryForFreshInstallIfNeeded()
        loadActivityEvents()
        loadBatteryHistory()
        loadThresholdHistory()
        loadSwitchStateHistory()
        loadBatteryAutomationConfig()
        activityEvents.add(ActivityEvent(serverStartMs, true, ActivityType.APP))
        activityEvents.add(ActivityEvent(serverStartMs, true, ActivityType.SCREEN))
        sampleSelfBattery(serverStartMs)
        automationLogger.log("server_start", JSONObject()
            .put("serverStartMs", serverStartMs)
            .put("serverId", serverId)
            .put("pid", android.os.Process.myPid())
            .put("androidRelease", android.os.Build.VERSION.RELEASE)
            .put("apiLevel", android.os.Build.VERSION.SDK_INT))
        startNetworkMonitor()
        heartbeat.scheduleAtFixedRate({
            val bytes = ": ping\n\n".toByteArray()
            for (c in sseClients.toList()) {
                if (!c.offer(bytes)) {
                    try { c.close() } catch (_: Exception) {}
                    sseClients.remove(c)
                }
            }
        }, 15, 15, TimeUnit.SECONDS)
        heartbeat.scheduleAtFixedRate({
            try {
                sampleSelfBattery(System.currentTimeMillis())
                evaluateBatteryAutomation()
            } catch (e: Exception) {
                Log.w(TAG, "Battery automation loop failed", e)
                automationLogger.log("error", JSONObject()
                    .put("source", "automation_loop")
                    .put("err", e.message ?: e.javaClass.simpleName))
            }
        }, 5, 60, TimeUnit.SECONDS)
    }

    override fun start(timeout: Int, daemon: Boolean) {
        super.start(timeout, daemon)
        startUdpDiscovery()
        startP2pServer()
        startDynamicSyncScheduler()
    }

    private fun startUdpDiscovery() {
        try {
            val socket = DatagramSocket(8766).apply {
                reuseAddress = true
                broadcast = true
            }
            udpSocket = socket

            udpReceiverThread = Thread({
                val buffer = ByteArray(2048)
                while (!socket.isClosed) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        socket.receive(packet)
                        val message = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        if (message.startsWith("WvClockDiscovery:")) {
                            val jsonStr = message.substring("WvClockDiscovery:".length)
                            val obj = JSONObject(jsonStr)
                            val id = obj.getString("id")
                            if (id != serverId) {
                                val name = obj.getString("name")
                                val url = obj.getString("url")
                                val battery = if (obj.has("battery")) obj.getInt("battery") else -1
                                val milliWatts = if (obj.has("milliWatts")) obj.getInt("milliWatts") else -1
                                val isAsleep = if (obj.has("isAsleep")) obj.getBoolean("isAsleep") else false
                                val ipAddress = if (obj.has("ipAddress")) obj.optString("ipAddress", "") else parseHostFromUrl(url) ?: ""
                                val macAddress = normalizeMacAddress(if (obj.has("macAddress")) obj.optString("macAddress", "") else "")
                                val prev = discoveredClocks[id]
                                val changed = prev == null
                                    || prev.isAsleep != isAsleep
                                    || Math.abs(prev.battery - battery) >= 5
                                discoveredClocks[id] = DiscoveredClock(
                                    id = id,
                                    name = name,
                                    url = url,
                                    lastSeen = System.currentTimeMillis(),
                                    battery = battery,
                                    milliWatts = milliWatts,
                                    isAsleep = isAsleep,
                                    ipAddress = ipAddress,
                                    macAddress = macAddress
                                )
                                if (changed) broadcastClocksUpdate()
                            }
                        }
                    } catch (e: Exception) {
                        if (socket.isClosed) break
                        Log.e(TAG, "UDP receive error", e)
                    }
                }
            }, "wv-clock-udp-receiver").apply { isDaemon = true }.also { it.start() }

            udpSenderExecutor.scheduleAtFixedRate({
                val url = lanUrlProvider()
                if (url != null) {
                    try {
                        val payload = JSONObject().apply {
                            put("id", serverId)
                            put("name", android.os.Build.MODEL)
                            put("url", url)
                            put("battery", batteryLevelProvider())
                            put("milliWatts", batteryMilliWattsProvider())
                            put("ipAddress", parseHostFromUrl(url) ?: "")
                            put("macAddress", normalizeMacAddress(macAddressProvider() ?: ""))
                            put("isAsleep", isScreenAsleep)
                        }
                        val msg = "WvClockDiscovery:$payload"
                        val bytes = msg.toByteArray(Charsets.UTF_8)
                        for (address in getBroadcastTargets()) {
                            val packet = DatagramPacket(bytes, bytes.size, address, 8766)
                            socket.send(packet)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to send UDP broadcast", e)
                    }
                }
            }, 1, 5, TimeUnit.SECONDS)

        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize UDP discovery", e)
        }
    }

    private fun stopUdpDiscovery() {
        try {
            udpSocket?.close()
        } catch (_: Exception) {}
        try {
            udpSenderExecutor.shutdownNow()
        } catch (_: Exception) {}
        udpReceiverThread?.interrupt()
    }

    private fun startP2pServer() {
        try {
            val socket = DatagramSocket(8767).apply {
                reuseAddress = true
            }
            p2pSocket = socket

            p2pThread = Thread({
                val buffer = ByteArray(2048)
                while (!socket.isClosed) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        socket.receive(packet)
                        
                        if (isMaster()) {
                            val requestStr = String(packet.data, 0, packet.length, Charsets.UTF_8)
                            val requestJson = JSONObject(requestStr)
                            if (requestJson.optString("type") == "ping") {
                                val t0 = requestJson.getLong("t0")
                                val t1 = System.currentTimeMillis() + calculatedOffsetMs
                                
                                val responseJson = JSONObject().apply {
                                    put("type", "pong")
                                    put("t0", t0)
                                    put("t1", t1)
                                    put("t2", System.currentTimeMillis() + calculatedOffsetMs)
                                }
                                val responseBytes = responseJson.toString().toByteArray(Charsets.UTF_8)
                                val responsePacket = DatagramPacket(
                                    responseBytes, responseBytes.size,
                                    packet.address, packet.port
                                )
                                socket.send(responsePacket)
                            }
                        }
                    } catch (e: Exception) {
                        if (socket.isClosed) break
                        Log.e(TAG, "P2P UDP receive error", e)
                    }
                }
            }, "wv-clock-p2p-receiver").apply { isDaemon = true }.also { it.start() }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start P2P UDP port 8767 server", e)
        }
    }

    private fun stopP2pServer() {
        try {
            p2pSocket?.close()
        } catch (_: Exception) {}
        try {
            p2pThread?.interrupt()
        } catch (_: Exception) {}
    }

    private fun isMaster(): Boolean {
        val masterUrl = state["screenClock_timeMasterUrl"]
        if (masterUrl.isNullOrEmpty()) return true
        val selfUrl = lanUrlProvider() ?: ""
        if (selfUrl.isNotEmpty() && masterUrl.startsWith(selfUrl)) return true
        if (masterUrl.contains("127.0.0.1") || masterUrl.contains("localhost")) return true
        return false
    }

    private fun getSelectedNtpServer(): String {
        val custom = state["screenClock_ntpServer"]
        return if (!custom.isNullOrBlank()) custom.trim() else "pool.ntp.org"
    }

    private fun extractHostFromUrl(url: String?): String? {
        if (url.isNullOrEmpty()) return null
        try {
            var clean = url.substringAfter("://").substringBefore("/")
            if (clean.contains(":")) {
                clean = clean.substringBefore(":")
            }
            return clean
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing host from URL: $url", e)
        }
        return null
    }

    private fun performP2pSync(masterHost: String): Long? {
        var clientSocket: DatagramSocket? = null
        try {
            val address = InetAddress.getByName(masterHost)
            clientSocket = DatagramSocket().apply { soTimeout = 1000 }
            
            val t0 = System.currentTimeMillis()
            val requestJson = JSONObject().apply {
                put("type", "ping")
                put("t0", t0)
            }
            val requestBytes = requestJson.toString().toByteArray(Charsets.UTF_8)
            val requestPacket = DatagramPacket(requestBytes, requestBytes.size, address, 8767)
            clientSocket.send(requestPacket)
            
            val buffer = ByteArray(2048)
            val receivePacket = DatagramPacket(buffer, buffer.size)
            clientSocket.receive(receivePacket)
            val t3 = System.currentTimeMillis()
            
            val responseStr = String(receivePacket.data, 0, receivePacket.length, Charsets.UTF_8)
            val responseJson = JSONObject(responseStr)
            if (responseJson.optString("type") == "pong" && responseJson.optLong("t0") == t0) {
                val t1 = responseJson.getLong("t1")
                val t2 = responseJson.getLong("t2")
                
                var rtt = (t3 - t0) - (t2 - t1)
                if (rtt < 0) rtt = t3 - t0
                
                val offset = ((t1 - t0) + (t2 - t3)) / 2
                Log.d(TAG, "P2P sync successful. RTT: ${rtt}ms, Offset: ${offset}ms")
                return offset
            }
        } catch (e: Exception) {
            Log.w(TAG, "P2P sync to master $masterHost failed")
        } finally {
            clientSocket?.close()
        }
        return null
    }

    private fun startDynamicSyncScheduler() {
        syncExecutor.scheduleAtFixedRate({
            try {
                val now = System.currentTimeMillis()
                val masterUrl = state["screenClock_timeMasterUrl"]
                val isSelf = isMaster()
                
                if (isSelf) {
                    // MASTER MODE: Poll Upstream NTP
                    val interval = 30000L
                    if (now - lastNtpSyncTime >= interval) {
                        val ntpHost = getSelectedNtpServer()
                        val offset = SntpClient.getOffset(ntpHost)
                        if (offset != null) {
                            calculatedOffsetMs = offset
                            lastNtpSyncTime = now
                            Log.i(TAG, "NTP Sync successful. New offset: $calculatedOffsetMs ms")
                        } else {
                            lastNtpSyncTime = now - interval + 5000L // retry in 5s
                        }
                    }
                } else {
                    // SLAVE MODE: Query Master P2P
                    val interval = 5000L
                    if (now - lastP2pSyncTime >= interval) {
                        val host = extractHostFromUrl(masterUrl)
                        if (host != null) {
                            val offset = performP2pSync(host)
                            if (offset != null) {
                                calculatedOffsetMs = offset
                                lastP2pSyncTime = now
                                Log.i(TAG, "P2P Sync successful. New offset: $calculatedOffsetMs ms")
                            } else {
                                lastP2pSyncTime = now - interval + 2000L // retry in 2s
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Dynamic sync scheduler error", e)
            }
        }, 1, 1, TimeUnit.SECONDS)
    }

    // Root-level static assets (not under web/) that the server exposes directly.
    private val rootAssets = mapOf(
        "/remote-bridge.js" to ("remote-bridge.js" to "application/javascript"),
        "/qrcode.min.js" to ("qrcode.min.js" to "application/javascript")
    )

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri ?: "/"
        
        // CORS preflight requests
        if (session.method == Method.OPTIONS) {
            return newFixedLengthResponse(Response.Status.OK, "text/plain", "").apply {
                addHeader("Access-Control-Allow-Origin", "*")
                addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
                addHeader("Access-Control-Allow-Headers", "Content-Type")
            }
        }

        val response = try {
            when {
                uri == "/api/clocks" && session.method == Method.GET -> handleGetClocks()
                uri == "/api/info" && session.method == Method.GET -> handleGetInfo()
                uri == "/api/time" && session.method == Method.GET -> handleGetTime()
                uri == "/api/state" && session.method == Method.GET -> handleGetState()
                uri == "/api/state" && session.method == Method.POST -> handlePostState(session)
                uri == "/api/wake" && session.method == Method.POST -> handlePostWake()
                uri == "/api/sleep" && session.method == Method.POST -> handlePostSleep()
                uri == "/api/battery-switch/state" && session.method == Method.GET -> handleBatterySwitchState(session)
                uri == "/api/battery-switch/on" && session.method == Method.POST -> handleBatterySwitchAction(session, "Power On", "ON")
                uri == "/api/battery-switch/off" && session.method == Method.POST -> handleBatterySwitchAction(session, "Power Off", "OFF")
                uri == "/api/battery-automation/config" && session.method == Method.GET -> handleBatteryAutomationConfigGet()
                uri == "/api/battery-automation/config" && session.method == Method.POST -> handleBatteryAutomationConfig(session)
                uri == "/api/battery-automation/debug" && session.method == Method.GET -> handleBatteryAutomationDebug()
                uri == "/api/battery/sample" && session.method == Method.POST -> handleBatterySampleNow()
                uri == "/api/automation-log" && session.method == Method.GET -> handleAutomationLog(session)
                uri == "/api/automation-log/clear" && session.method == Method.POST -> handleAutomationLogClear(session)
                uri == "/api/events" && session.method == Method.GET -> handleSse()
                uri == "/api/url" && session.method == Method.GET -> handleGetUrl()
                rootAssets.containsKey(uri) -> {
                    val (assetPath, mime) = rootAssets.getValue(uri)
                    rootAssetResponse(assetPath, mime)
                }
                else -> serveAsset(uri)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "serve error for $uri", t)
            newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR,
                "text/plain",
                t.message ?: "error"
            )
        }

        // Add CORS to any /api/ endpoint responses
        if (uri.startsWith("/api/")) {
            response.addHeader("Access-Control-Allow-Origin", "*")
            response.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            response.addHeader("Access-Control-Allow-Headers", "Content-Type")
        }
        return response
    }

    private fun handleGetClocks(): Response {
        val now = System.currentTimeMillis()
        val list = discoveredClocks.values.filter { now - it.lastSeen < 15000 }
        val array = JSONArray()
        for (clk in list) {
            val obj = JSONObject().apply {
                put("id", clk.id)
                put("name", clk.name)
                put("url", clk.url)
                put("isSelf", false)
                put("battery", clk.battery)
                put("milliWatts", clk.milliWatts)
                put("ipAddress", if (clk.ipAddress.isNotBlank()) clk.ipAddress else (parseHostFromUrl(clk.url) ?: ""))
                put("macAddress", normalizeMacAddress(clk.macAddress))
                put("isAsleep", clk.isAsleep)
            }
            array.put(obj)
        }
        val selfUrl = lanUrlProvider() ?: "http://127.0.0.1:$port/"
        val selfObj = JSONObject().apply {
            put("id", serverId)
            put("name", android.os.Build.MODEL + " (This Clock)")
            put("url", selfUrl)
            put("isSelf", true)
            put("battery", batteryLevelProvider())
            put("milliWatts", batteryMilliWattsProvider())
            put("ipAddress", parseHostFromUrl(selfUrl) ?: "")
            put("macAddress", normalizeMacAddress(macAddressProvider() ?: ""))
            put("isAsleep", isScreenAsleep)
        }
        array.put(selfObj)

        return newFixedLengthResponse(Response.Status.OK, "application/json", array.toString()).apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    // ---------------- state ----------------

    private fun handleGetTime(): Response {
        val t1 = System.currentTimeMillis() + calculatedOffsetMs
        val json = JSONObject().apply {
            put("t1", t1)
            put("t2", System.currentTimeMillis() + calculatedOffsetMs)
            put("now", t1) // legacy field for older bridge versions
        }.toString()
        return newFixedLengthResponse(Response.Status.OK, "application/json", json).apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    private fun parseHostFromUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return try {
            java.net.URI(url).host
        } catch (_: Exception) {
            null
        }
    }

    private fun normalizeMacAddress(raw: String): String {
        val normalized = raw.trim().replace('-', ':').uppercase()
        if (!Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$").matches(normalized)) return ""
        if (normalized == "00:00:00:00:00:00") return ""
        return normalized
    }

    private fun resolveInfoIpAddress(): String {
        val fromLanUrl = parseHostFromUrl(lanUrlProvider())
        if (!fromLanUrl.isNullOrBlank()) return fromLanUrl

        try {
            val wm = context.applicationContext.getSystemService(android.content.Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            @Suppress("DEPRECATION")
            val ipInt = wm?.connectionInfo?.ipAddress ?: 0
            if (ipInt != 0) {
                val b1 = ipInt and 0xff
                val b2 = ipInt shr 8 and 0xff
                val b3 = ipInt shr 16 and 0xff
                val b4 = ipInt shr 24 and 0xff
                val wifiIp = "$b1.$b2.$b3.$b4"
                if (wifiIp != "0.0.0.0") return wifiIp
            }
        } catch (_: Exception) {}

        return try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
            val it = interfaces?.toList().orEmpty()
            val preferred = listOf("wlan0", "wifi0", "eth0")
            fun findIpFor(ifName: String): String? {
                val ni = it.firstOrNull { n ->
                    n != null && n.name.equals(ifName, ignoreCase = true) && n.isUp && !n.isLoopback
                } ?: return null
                return ni.inetAddresses
                    ?.toList()
                    ?.firstOrNull { a -> a is java.net.Inet4Address && !a.isLoopbackAddress }
                    ?.hostAddress
            }

            for (name in preferred) {
                val ip = findIpFor(name)
                if (!ip.isNullOrBlank()) return ip
            }

            it.asSequence()
                .filter { n -> n != null && n.isUp && !n.isLoopback }
                .flatMap { n -> n.inetAddresses?.toList().orEmpty().asSequence() }
                .firstOrNull { a -> a is java.net.Inet4Address && !a.isLoopbackAddress }
                ?.hostAddress
                ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun handleGetState(): Response {
        // Scrub per-client UI keys defensively in case any historical value leaked in.
        for (k in perClientUiKeys) state.remove(k)
        val json = publicStateSnapshot().toString()
        return newFixedLengthResponse(Response.Status.OK, "application/json", json).apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    private fun handlePostState(session: IHTTPSession): Response {
        val files = HashMap<String, String>()
        session.parseBody(files)
        val raw = files["postData"] ?: session.parms["postData"] ?: ""
        val obj = JSONObject(raw)
        val key = obj.getString("key")
        val value: String? = if (obj.isNull("value")) null else obj.optString("value", "")

        if (perClientUiKeys.contains(key)) {
            // Never store per-client UI navigation keys on the server.
            state.remove(key)
            return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"ok\":true,\"ignored\":true}")
        }

        val sanitizedValue = if (key == "screenClock_state" && value != null) {
            try {
                val parsed = JSONObject(value)
                parsed.remove("batterySettings")
                parsed.remove("presenceSettings")
                parsed.toString()
            } catch (_: Exception) {
                value
            }
        } else {
            value
        }

        if (sanitizedValue == null) state.remove(key) else state[key] = sanitizedValue

        if (key == "screenClock_timeMasterUrl" || key == "screenClock_ntpServer") {
            lastNtpSyncTime = 0L
            lastP2pSyncTime = 0L
        }
        // Note: screenClock_state used to trigger recordThresholdSnapshot here,
        // but that produced spurious threshold-line oscillations in the battery
        // chart (fallback settings landed in the history when state raced).
        // Threshold snapshots are now recorded ONLY from handleBatteryAutomationConfig
        // and loadBatteryAutomationConfig — the authoritative sources.

        if (!perDeviceKeys.contains(key)) {
            broadcast(key, sanitizedValue)
        }
        onStateChangedListener?.invoke(key, sanitizedValue)
        return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"ok\":true}")
    }

    private fun clampPct(value: Int, fallback: Int): Int {
        return value.coerceIn(0, 100)
    }

    private fun parseBatterySettingsObject(src: JSONObject?): BatterySettings {
        val fallback = BatterySettings(false, "", 40, 85)
        if (src == null) return fallback
        val enabled = src.optBoolean("enabled", false)
        val switchIp = src.optString("switchIp", "").trim()
        var thresholdOnPct = clampPct(src.optInt("thresholdOnPct", 40), 40)
        val thresholdOffPct = clampPct(src.optInt("thresholdOffPct", 85), 85)
        if (thresholdOnPct >= thresholdOffPct) thresholdOnPct = (thresholdOffPct - 1).coerceAtLeast(0)
        return BatterySettings(enabled, switchIp, thresholdOnPct, thresholdOffPct)
    }

    private fun getBatterySettingsFromState(): BatterySettings {
        val fallback = BatterySettings(false, "", 40, 85)
        return try {
            val explicitRaw = state["screenClock_batteryAutomation"]
            if (!explicitRaw.isNullOrBlank()) parseBatterySettingsObject(JSONObject(explicitRaw)) else fallback
        } catch (_: Exception) {
            fallback
        }
    }

    private fun handleBatteryAutomationConfigGet(): Response {
        // Returns the authoritative on-device automation config so remote
        // browsers can seed their form from the server instead of blindly
        // POSTing their own (empty) localStorage back and overwriting it.
        val settings = getBatterySettingsFromState()
        val hasPersisted = hasPersistedBatterySettingsInState()
        val out = JSONObject().apply {
            put("ok", true)
            put("hasPersistedConfig", hasPersisted)
            put("settings", JSONObject().apply {
                put("enabled", settings.enabled)
                put("switchIp", settings.switchIp)
                put("thresholdOnPct", settings.thresholdOnPct)
                put("thresholdOffPct", settings.thresholdOffPct)
            })
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", out.toString()).apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    private fun handleBatteryAutomationConfig(session: IHTTPSession): Response {
        return try {
            val files = HashMap<String, String>()
            session.parseBody(files)
            val raw = files["postData"] ?: session.parms["postData"] ?: ""
            val obj = JSONObject(raw)
            val settings = parseBatterySettingsObject(obj)

            val payload = JSONObject().apply {
                put("enabled", settings.enabled)
                put("switchIp", settings.switchIp)
                put("thresholdOnPct", settings.thresholdOnPct)
                put("thresholdOffPct", settings.thresholdOffPct)
            }.toString()

            state["screenClock_batteryAutomation"] = payload
            saveBatteryAutomationConfig(payload)
            recordThresholdSnapshot(settings, System.currentTimeMillis())
            automationLogger.log("config_received", JSONObject()
                .put("enabled", settings.enabled)
                .put("switchIp", settings.switchIp)
                .put("thOn", settings.thresholdOnPct)
                .put("thOff", settings.thresholdOffPct))
            onStateChangedListener?.invoke("screenClock_batteryAutomation", payload)

            val out = JSONObject().apply {
                put("ok", true)
                put("settings", JSONObject(payload))
            }
            newFixedLengthResponse(Response.Status.OK, "application/json", out.toString())
        } catch (e: Exception) {
            val out = JSONObject().put("ok", false).put("error", e.message ?: "Invalid payload")
            newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json", out.toString())
        }
    }

    private fun trimBatteryHistory(nowMs: Long = System.currentTimeMillis()) {
        val cutoff = nowMs - batteryRetentionMs
        val filtered = batteryHistory.filter { it.timestampMs >= cutoff }.sortedBy { it.timestampMs }
        batteryHistory.clear()
        val keep = if (filtered.size > batteryMaxPoints) filtered.takeLast(batteryMaxPoints) else filtered
        batteryHistory.addAll(keep)
    }

    private fun trimThresholdHistory(nowMs: Long = System.currentTimeMillis()) {
        val cutoff = nowMs - batteryRetentionMs
        val sorted = thresholdHistory.sortedBy { it.timestampMs }
        if (sorted.isEmpty()) return
        var firstIdx = sorted.indexOfFirst { it.timestampMs >= cutoff }
        if (firstIdx < 0) firstIdx = sorted.size - 1
        val keepFrom = (firstIdx - 1).coerceAtLeast(0)
        thresholdHistory.clear()
        thresholdHistory.addAll(sorted.subList(keepFrom, sorted.size))
    }

    private fun trimSwitchStateHistory(nowMs: Long = System.currentTimeMillis()) {
        val cutoff = nowMs - batteryRetentionMs
        val sorted = switchStateHistory.filter { it.timestampMs >= cutoff }.sortedBy { it.timestampMs }
        if (sorted.isEmpty()) {
            switchStateHistory.clear()
            return
        }
        var keepFrom = 0
        val firstInWindow = sorted.indexOfFirst { it.timestampMs >= cutoff }
        if (firstInWindow > 0) keepFrom = firstInWindow - 1
        switchStateHistory.clear()
        switchStateHistory.addAll(sorted.subList(keepFrom, sorted.size))
    }

    private fun loadBatteryHistory() {
        try {
            if (!batteryFile.exists()) return
            val arr = JSONArray(batteryFile.readText())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                batteryHistory.add(BatteryPoint(obj.getLong("ts"), obj.getInt("battery")))
            }
            trimBatteryHistory()
        } catch (e: Exception) {
            Log.w(TAG, "Could not load battery history", e)
        }
    }

    private fun saveBatteryHistory() {
        try {
            trimBatteryHistory()
            val arr = JSONArray()
            batteryHistory.sortedBy { it.timestampMs }.forEach { p ->
                arr.put(JSONObject().put("ts", p.timestampMs).put("battery", p.batteryPct))
            }
            batteryFile.writeText(arr.toString())
        } catch (e: Exception) {
            Log.w(TAG, "Could not save battery history", e)
        }
    }

    private fun loadThresholdHistory() {
        try {
            if (!thresholdFile.exists()) return
            val arr = JSONArray(thresholdFile.readText())
            val raw = mutableListOf<ThresholdPoint>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                raw.add(
                    ThresholdPoint(
                        obj.getLong("ts"),
                        obj.getInt("thresholdOnPct"),
                        obj.getInt("thresholdOffPct")
                    )
                )
            }
            val compacted = compactThresholdHistory(raw)
            thresholdHistory.clear()
            thresholdHistory.addAll(compacted)
            if (compacted.size != raw.size) {
                saveThresholdHistory()
                Log.i(TAG, "Compacted threshold history from ${raw.size} to ${compacted.size} points")
            }
            trimThresholdHistory()
        } catch (e: Exception) {
            Log.w(TAG, "Could not load threshold history", e)
        }
    }

    /**
     * Compact threshold history:
     * 1. Sort by timestamp.
     * 2. Drop the hard-coded fallback pair (40, 85) whenever the preceding point
     *    already matches the current persisted settings — those are the historical
     *    spurious recordings from before A.6.
     * 3. Collapse consecutive duplicates.
     * Idempotent and one-way (only removes; never adds).
     */
    private fun compactThresholdHistory(points: List<ThresholdPoint>): List<ThresholdPoint> {
        val sorted = points.sortedBy { it.timestampMs }
        if (sorted.isEmpty()) return sorted
        val current = try {
            val raw = state["screenClock_batteryAutomation"]
            if (!raw.isNullOrBlank()) parseBatterySettingsObject(JSONObject(raw)) else null
        } catch (_: Exception) { null }
        val out = mutableListOf<ThresholdPoint>()
        for (p in sorted) {
            val last = out.lastOrNull()
            // Drop spurious fallback (40, 85) when neighbours are the real current values.
            val isFallback = p.thresholdOnPct == 40 && p.thresholdOffPct == 85
            val currentDiffers = current != null
                && (current.thresholdOnPct != 40 || current.thresholdOffPct != 85)
            if (isFallback && currentDiffers && last != null
                && last.thresholdOnPct == current!!.thresholdOnPct
                && last.thresholdOffPct == current.thresholdOffPct) {
                continue
            }
            // Collapse consecutive duplicates.
            if (last != null && last.thresholdOnPct == p.thresholdOnPct && last.thresholdOffPct == p.thresholdOffPct) {
                continue
            }
            out.add(p)
        }
        return out
    }

    private fun loadSwitchStateHistory() {
        try {
            if (!switchStateFile.exists()) return
            val arr = JSONArray(switchStateFile.readText())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                switchStateHistory.add(SwitchStatePoint(obj.getLong("ts"), if (obj.optInt("on", 0) != 0) 1 else 0))
            }
            trimSwitchStateHistory()
        } catch (e: Exception) {
            Log.w(TAG, "Could not load switch state history", e)
        }
    }

    private fun saveThresholdHistory() {
        try {
            trimThresholdHistory()
            val arr = JSONArray()
            thresholdHistory.sortedBy { it.timestampMs }.forEach { p ->
                arr.put(
                    JSONObject()
                        .put("ts", p.timestampMs)
                        .put("thresholdOnPct", p.thresholdOnPct)
                        .put("thresholdOffPct", p.thresholdOffPct)
                )
            }
            thresholdFile.writeText(arr.toString())
        } catch (e: Exception) {
            Log.w(TAG, "Could not save threshold history", e)
        }
    }

    private fun saveSwitchStateHistory() {
        try {
            trimSwitchStateHistory()
            val arr = JSONArray()
            switchStateHistory.sortedBy { it.timestampMs }.forEach { p ->
                arr.put(JSONObject().put("ts", p.timestampMs).put("on", p.on))
            }
            switchStateFile.writeText(arr.toString())
        } catch (e: Exception) {
            Log.w(TAG, "Could not save switch state history", e)
        }
    }

    private fun recordSwitchState(power: String?, nowMs: Long = System.currentTimeMillis()) {
        val on = if ((power ?: "").uppercase() == "ON") 1 else 0
        val prev = switchStateHistory.lastOrNull()
        if (prev != null && prev.on == on) return
        switchStateHistory.add(SwitchStatePoint(nowMs, on))
        saveSwitchStateHistory()
    }

    private fun sampleSelfBattery(nowMs: Long = System.currentTimeMillis(), forcePoint: Boolean = false) {
        val level = batteryLevelProvider()
        if (level < 0) return
        val bucket = (nowMs / batteryBucketMs) * batteryBucketMs
        if (!forcePoint && bucket == lastBatterySampleBucketMs) return
        lastBatterySampleBucketMs = bucket
        val sampleTs = if (forcePoint) nowMs else bucket
        batteryHistory.add(BatteryPoint(sampleTs, clampPct(level, 0)))
        saveBatteryHistory()
        automationLogger.log("sample_battery", JSONObject()
            .put("batteryPct", level)
            .put("milliWatts", batteryMilliWattsProvider())
            .put("bucketTs", sampleTs)
            .put("forced", forcePoint))
    }

    private fun handleBatterySampleNow(): Response {
        sampleSelfBattery(System.currentTimeMillis(), true)
        return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"ok\":true}")
    }

    private fun hasPersistedBatterySettingsInState(): Boolean {
        val explicitRaw = state["screenClock_batteryAutomation"]
        if (!explicitRaw.isNullOrBlank()) {
            return try {
                val obj = JSONObject(explicitRaw)
                obj.has("thresholdOffPct") && obj.has("thresholdOnPct")
            } catch (_: Exception) {
                false
            }
        }
        return false
    }

    private fun recordThresholdSnapshot(settings: BatterySettings, nowMs: Long = System.currentTimeMillis()) {
        // A.6: only accept snapshots when the settings we are about to record
        // exactly match the currently-persisted in-memory payload. This eliminates
        // fallback (40, 85) and race-window values from ever entering the
        // history, which caused the horizontal threshold lines in the battery
        // chart to oscillate.
        if (!hasPersistedBatterySettingsInState()) {
            automationLogger.log("threshold_snapshot_rejected", JSONObject()
                .put("reason", "no_persisted_settings")
                .put("thOn", settings.thresholdOnPct)
                .put("thOff", settings.thresholdOffPct))
            return
        }
        val explicit = state["screenClock_batteryAutomation"]
        val persisted = try {
            if (!explicit.isNullOrBlank()) parseBatterySettingsObject(JSONObject(explicit)) else null
        } catch (_: Exception) { null }
        if (persisted == null
            || persisted.thresholdOnPct != settings.thresholdOnPct
            || persisted.thresholdOffPct != settings.thresholdOffPct) {
            automationLogger.log("threshold_snapshot_rejected", JSONObject()
                .put("reason", "mismatch_state")
                .put("thOn", settings.thresholdOnPct)
                .put("thOff", settings.thresholdOffPct)
                .put("persistedOn", persisted?.thresholdOnPct ?: JSONObject.NULL)
                .put("persistedOff", persisted?.thresholdOffPct ?: JSONObject.NULL))
            return
        }
        val next = ThresholdPoint(nowMs, settings.thresholdOnPct, settings.thresholdOffPct)
        val prev = thresholdHistory.lastOrNull()
        if (prev != null && prev.thresholdOnPct == next.thresholdOnPct && prev.thresholdOffPct == next.thresholdOffPct) {
            return
        }
        thresholdHistory.add(next)
        saveThresholdHistory()
        automationLogger.log("threshold_snapshot_recorded", JSONObject()
            .put("thOn", settings.thresholdOnPct)
            .put("thOff", settings.thresholdOffPct))
    }

    // ---- Battery-automation config persistence (A.1) ----

    private fun loadBatteryAutomationConfig() {
        try {
            if (!batteryAutomationFile.exists()) {
                automationLogger.log("config_loaded_from_disk", JSONObject()
                    .put("existed", false)
                    .put("parsedOk", false))
                return
            }
            val raw = batteryAutomationFile.readText(Charsets.UTF_8)
            val obj = JSONObject(raw)
            val settings = parseBatterySettingsObject(obj)
            // Re-serialise via parseBatterySettingsObject-normalised payload so
            // state and disk stay identical after any legacy schema drift.
            val normalised = JSONObject().apply {
                put("enabled", settings.enabled)
                put("switchIp", settings.switchIp)
                put("thresholdOnPct", settings.thresholdOnPct)
                put("thresholdOffPct", settings.thresholdOffPct)
            }.toString()
            state["screenClock_batteryAutomation"] = normalised
            automationLogger.log("config_loaded_from_disk", JSONObject()
                .put("existed", true)
                .put("parsedOk", true)
                .put("enabled", settings.enabled)
                .put("switchIp", settings.switchIp)
                .put("thOn", settings.thresholdOnPct)
                .put("thOff", settings.thresholdOffPct))
            // One deliberate snapshot at boot so the chart has an anchor point.
            recordThresholdSnapshot(settings)
        } catch (e: Exception) {
            automationLogger.log("config_loaded_from_disk", JSONObject()
                .put("existed", true)
                .put("parsedOk", false)
                .put("err", e.message ?: e.javaClass.simpleName))
            Log.w(TAG, "Could not load battery automation config from disk", e)
        }
    }

    private fun saveBatteryAutomationConfig(payload: String) {
        try {
            val parent = batteryAutomationFile.parentFile
            val tmp = java.io.File(parent, "${batteryAutomationFile.name}.tmp")
            tmp.writeText(payload, Charsets.UTF_8)
            if (batteryAutomationFile.exists()) batteryAutomationFile.delete()
            if (!tmp.renameTo(batteryAutomationFile)) {
                // Fallback if renameTo fails across FS quirks.
                batteryAutomationFile.writeText(payload, Charsets.UTF_8)
                try { tmp.delete() } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not save battery automation config", e)
            automationLogger.log("error", JSONObject()
                .put("source", "save_config")
                .put("err", e.message ?: e.javaClass.simpleName))
        }
    }

    // ---- Network + power-save diagnostics (A.5) ----

    private fun startNetworkMonitor() {
        try {
            val cm = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
                as? android.net.ConnectivityManager ?: return
            val cb = object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    automationLogger.log("network_available", currentNetworkFields())
                }
                override fun onLost(network: android.net.Network) {
                    automationLogger.log("network_lost", currentNetworkFields())
                }
                override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
                    automationLogger.log("network_capabilities_changed", currentNetworkFields())
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (e: Exception) {
            Log.w(TAG, "Could not register default network callback", e)
        }
    }

    private fun currentNetworkFields(): JSONObject {
        val info = defaultNetworkInfo()
        return JSONObject().apply {
            put("transport", info.first ?: JSONObject.NULL)
            put("validated", info.second)
            put("rssiDbm", info.third ?: JSONObject.NULL)
            put("powerSaveMode", isInPowerSaveMode())
        }
    }

    /** Returns (transport, validated, rssiDbm-or-null-when-not-wifi). */
    private fun defaultNetworkInfo(): Triple<String?, Boolean, Int?> {
        return try {
            val cm = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
                as? android.net.ConnectivityManager ?: return Triple(null, false, null)
            val network = cm.activeNetwork ?: return Triple(null, false, null)
            val caps = cm.getNetworkCapabilities(network) ?: return Triple(null, false, null)
            val transport = when {
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
                else -> "OTHER"
            }
            val validated = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val rssi = if (transport == "WIFI") {
                val wm = context.getSystemService(android.content.Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
                @Suppress("DEPRECATION") val r = wm?.connectionInfo?.rssi
                if (r != null && r != -127) r else null
            } else null
            Triple(transport, validated, rssi)
        } catch (_: Exception) { Triple(null, false, null) }
    }

    private fun isInPowerSaveMode(): Boolean {
        return try {
            val pm = context.getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
            pm?.isPowerSaveMode == true
        } catch (_: Exception) { false }
    }

    /** Base fields shared by every automation-loop log entry. */
    private fun automationBaseFields(settings: BatterySettings, battery: Int, targetState: String?): JSONObject {
        val net = defaultNetworkInfo()
        return JSONObject().apply {
            put("batteryPct", battery)
            put("settingsEnabled", settings.enabled)
            put("switchIp", settings.switchIp)
            put("thOn", settings.thresholdOnPct)
            put("thOff", settings.thresholdOffPct)
            put("targetState", targetState ?: JSONObject.NULL)
            put("lastAction", if (lastAutomationAction.isBlank()) JSONObject.NULL else lastAutomationAction)
            put("wifiLockHeld", wifiLockHeldProvider())
            put("powerSaveMode", isInPowerSaveMode())
            put("defaultNetwork", net.first ?: JSONObject.NULL)
            put("networkValidated", net.second)
            put("rssiDbm", net.third ?: JSONObject.NULL)
        }
    }

    // ---- Automation log HTTP endpoints (A.4) ----

    private fun handleAutomationLog(session: IHTTPSession): Response {
        val tailParam = session.parms["tail"]?.toIntOrNull()
        val sinceParam = session.parms["since"]?.toLongOrNull()
        var body = automationLogger.readAll()
        if (sinceParam != null) {
            body = body.lineSequence()
                .filter { line ->
                    if (line.isBlank()) return@filter false
                    try { JSONObject(line).optLong("ts", 0L) >= sinceParam } catch (_: Exception) { false }
                }
                .joinToString(separator = "\n", postfix = if (body.endsWith("\n")) "\n" else "")
        }
        if (tailParam != null && tailParam > 0) {
            val lines = body.trimEnd('\n').split('\n').filter { it.isNotEmpty() }
            body = if (lines.size <= tailParam) {
                if (lines.isEmpty()) "" else lines.joinToString("\n") + "\n"
            } else {
                lines.takeLast(tailParam).joinToString("\n") + "\n"
            }
        }
        return newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", body).apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    private fun handleAutomationLogClear(session: IHTTPSession): Response {
        val confirm = session.parms["confirm"]
        if (confirm != "1") {
            val out = JSONObject().put("ok", false).put("error", "confirm=1 required")
            return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json", out.toString())
        }
        automationLogger.clear()
        return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"ok\":true}")
    }

    /**
     * Persistent JSON-lines log for battery automation diagnostics.
     * Size-based rotation to keep ~500 KB total on disk. All writes go through
     * a dedicated single-threaded executor so the network / heartbeat threads
     * never block on I/O.
     */
    private inner class AutomationLogger {
        private val logFile = java.io.File(context.filesDir, "automation.log")
        private val rotatedFile = java.io.File(context.filesDir, "automation.log.1")
        private val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "wv-clock-automation-logger").apply { isDaemon = true }
        }
        private val maxBytes = 256L * 1024
        private val isoFmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
            .also { it.timeZone = java.util.TimeZone.getTimeZone("UTC") }

        fun log(event: String, extras: JSONObject = JSONObject()) {
            val ts = System.currentTimeMillis()
            executor.execute {
                try {
                    val record = JSONObject().apply {
                        put("ts", ts)
                        put("isoTs", synchronized(isoFmt) { isoFmt.format(java.util.Date(ts)) })
                        put("event", event)
                        val keys = extras.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            put(k, extras.opt(k))
                        }
                    }
                    rotateIfNeeded()
                    java.io.FileOutputStream(logFile, true).use { fos ->
                        fos.write((record.toString() + "\n").toByteArray(Charsets.UTF_8))
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "AutomationLogger write failed", e)
                }
            }
        }

        private fun rotateIfNeeded() {
            try {
                if (logFile.exists() && logFile.length() >= maxBytes) {
                    if (rotatedFile.exists()) rotatedFile.delete()
                    logFile.renameTo(rotatedFile)
                }
            } catch (_: Exception) { }
        }

        fun readAll(): String {
            val sb = StringBuilder()
            try {
                if (rotatedFile.exists()) sb.append(rotatedFile.readText(Charsets.UTF_8))
                if (logFile.exists()) sb.append(logFile.readText(Charsets.UTF_8))
            } catch (e: Exception) {
                Log.w(TAG, "AutomationLogger read failed", e)
            }
            return sb.toString()
        }

        fun clear() {
            try {
                if (logFile.exists()) logFile.delete()
                if (rotatedFile.exists()) rotatedFile.delete()
            } catch (_: Exception) { }
        }
    }

    private fun normalizeSwitchHost(input: String): String {
        val raw = input.trim()
        if (raw.isEmpty()) return ""
        return try {
            val full = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "http://$raw"
            val uri = java.net.URI(full)
            if (uri.port > 0) "${uri.host}:${uri.port}" else (uri.host ?: raw)
        } catch (_: Exception) {
            raw.removePrefix("http://").removePrefix("https://").trimEnd('/')
        }
    }

    private fun tasmotaCommand(hostInput: String, command: String): JSONObject {
        val host = normalizeSwitchHost(hostInput)
        if (host.isBlank()) throw IllegalArgumentException("Missing switch host")
        val encoded = java.net.URLEncoder.encode(command, "UTF-8")
        val url = URL("http://$host/cm?cmnd=$encoded")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 4000
            readTimeout = 4000
        }
        return try {
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            try {
                JSONObject(body)
            } catch (_: Exception) {
                JSONObject().put("raw", body)
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun normalizedPower(payload: JSONObject?): String? {
        if (payload == null) return null
        val any = when {
            payload.has("POWER") -> payload.opt("POWER")
            payload.has("Power") -> payload.opt("Power")
            payload.has("power") -> payload.opt("power")
            else -> null
        }
        return when (any) {
            is String -> when (any.uppercase()) {
                "ON" -> "ON"
                "OFF" -> "OFF"
                else -> null
            }
            is Number -> if (any.toInt() == 0) "OFF" else "ON"
            is Boolean -> if (any) "ON" else "OFF"
            else -> null
        }
    }

    private fun evaluateBatteryAutomation() {
        val settings = getBatterySettingsFromState()
        val battery = batteryLevelProvider()

        if (!settings.enabled) {
            automationLogger.log("automation_skip", automationBaseFields(settings, battery, null).put("reason", "disabled"))
            return
        }
        if (settings.switchIp.isBlank()) {
            automationLogger.log("automation_skip", automationBaseFields(settings, battery, null).put("reason", "no_switch_ip"))
            return
        }
        if (battery < 0) {
            automationLogger.log("automation_skip", automationBaseFields(settings, battery, null).put("reason", "battery_unavailable"))
            return
        }

        // Target state uses hysteresis: above thOff → OFF, below thOn → ON.
        // Inside the band the target sticks to whatever we last commanded so
        // that we keep sending OFF heartbeats during the whole descent.
        val targetState = when {
            battery >= settings.thresholdOffPct -> "off"
            battery <= settings.thresholdOnPct -> "on"
            else -> if (lastAutomationAction == "off") "off" else "on"
        }

        automationLogger.log("automation_tick", automationBaseFields(settings, battery, targetState))

        if (targetState == "off") {
            // Heartbeat: always send Backlog Power1 0; RuleTimer1 <safety>
            // — this resets the switch-side dead-man's-switch timer every tick.
            // We deliberately do not short-circuit when the switch is already OFF;
            // the heartbeat is the whole point.
            val command = "Backlog Power1 0; RuleTimer1 $safetyTimerSec"
            val startMs = System.currentTimeMillis()
            try {
                val raw = tasmotaCommand(settings.switchIp, command)
                val elapsed = System.currentTimeMillis() - startMs
                recordSwitchState("OFF")
                lastAutomationAction = "off"
                lastAutomationActionAtMs = System.currentTimeMillis()
                automationLogger.log("switch_command_sent", automationBaseFields(settings, battery, targetState)
                    .put("commandSent", command)
                    .put("commandOk", true)
                    .put("elapsedMs", elapsed)
                    .put("raw", raw.toString().take(200)))
            } catch (e: Exception) {
                automationLogger.log("switch_command_sent", automationBaseFields(settings, battery, targetState)
                    .put("commandSent", command)
                    .put("commandOk", false)
                    .put("elapsedMs", System.currentTimeMillis() - startMs)
                    .put("err", e.message ?: e.javaClass.simpleName))
                Log.w(TAG, "Battery automation OFF heartbeat failed", e)
            }
        } else {
            // ON is a one-shot: query first, only send if the switch isn't already ON.
            var currentPower: String? = null
            val queryStart = System.currentTimeMillis()
            try {
                val currentRaw = tasmotaCommand(settings.switchIp, "Power")
                currentPower = normalizedPower(currentRaw)
                if (currentPower != null) recordSwitchState(currentPower)
                automationLogger.log("switch_query", automationBaseFields(settings, battery, targetState)
                    .put("querySucceeded", true)
                    .put("queriedPower", currentPower ?: JSONObject.NULL)
                    .put("elapsedMs", System.currentTimeMillis() - queryStart))
            } catch (e: Exception) {
                automationLogger.log("switch_query", automationBaseFields(settings, battery, targetState)
                    .put("querySucceeded", false)
                    .put("elapsedMs", System.currentTimeMillis() - queryStart)
                    .put("err", e.message ?: e.javaClass.simpleName))
            }
            if (currentPower == "ON") {
                lastAutomationAction = "on"
                return
            }
            val cmdStart = System.currentTimeMillis()
            try {
                val raw = tasmotaCommand(settings.switchIp, "Power On")
                val power = normalizedPower(raw) ?: "ON"
                recordSwitchState(power)
                lastAutomationAction = "on"
                lastAutomationActionAtMs = System.currentTimeMillis()
                automationLogger.log("switch_command_sent", automationBaseFields(settings, battery, targetState)
                    .put("commandSent", "Power On")
                    .put("commandOk", true)
                    .put("elapsedMs", System.currentTimeMillis() - cmdStart)
                    .put("raw", raw.toString().take(200)))
            } catch (e: Exception) {
                automationLogger.log("switch_command_sent", automationBaseFields(settings, battery, targetState)
                    .put("commandSent", "Power On")
                    .put("commandOk", false)
                    .put("elapsedMs", System.currentTimeMillis() - cmdStart)
                    .put("err", e.message ?: e.javaClass.simpleName))
                Log.w(TAG, "Battery automation ON command failed", e)
            }
        }
    }

    private fun handleBatteryAutomationDebug(): Response {
        val now = System.currentTimeMillis()
        val settings = getBatterySettingsFromState()
        val battery = batteryLevelProvider()
        val desiredAction = when {
            battery < 0 -> ""
            battery >= settings.thresholdOffPct -> "off"
            battery <= settings.thresholdOnPct -> "on"
            else -> ""
        }
        val cooldownRemainingMs = (minAutomationActionIntervalMs - (now - lastAutomationActionAtMs)).coerceAtLeast(0L)
        val blockedByCooldown = desiredAction.isNotBlank() && desiredAction == lastAutomationAction && cooldownRemainingMs > 0L

        val reason = when {
            !settings.enabled -> "disabled"
            settings.switchIp.isBlank() -> "missing-switch-ip"
            battery < 0 -> "battery-unavailable"
            desiredAction.isBlank() -> "within-hysteresis-band"
            blockedByCooldown -> "cooldown-blocked"
            else -> "would-send-${desiredAction.uppercase()}"
        }

        var queriedSwitchPower: String? = null
        var queryError: String? = null
        if (settings.switchIp.isNotBlank()) {
            try {
                val raw = tasmotaCommand(settings.switchIp, "Power")
                queriedSwitchPower = normalizedPower(raw)
                if (queriedSwitchPower != null) recordSwitchState(queriedSwitchPower)
            } catch (e: Exception) {
                queryError = e.message ?: "switch-query-failed"
            }
        }

        val out = JSONObject().apply {
            put("ok", true)
            put("nowMs", now)
            put("batteryPct", battery)
            put("settings", JSONObject().apply {
                put("enabled", settings.enabled)
                put("switchIp", settings.switchIp)
                put("thresholdOnPct", settings.thresholdOnPct)
                put("thresholdOffPct", settings.thresholdOffPct)
            })
            put("decision", JSONObject().apply {
                put("desiredAction", if (desiredAction.isBlank()) JSONObject.NULL else desiredAction)
                put("reason", reason)
                put("blockedByCooldown", blockedByCooldown)
            })
            put("cooldown", JSONObject().apply {
                put("lastAutomationAction", if (lastAutomationAction.isBlank()) JSONObject.NULL else lastAutomationAction)
                put("lastAutomationActionAtMs", lastAutomationActionAtMs)
                put("minIntervalMs", minAutomationActionIntervalMs)
                put("remainingMs", cooldownRemainingMs)
            })
            put("switchState", JSONObject().apply {
                put("queriedPower", queriedSwitchPower ?: JSONObject.NULL)
                put("queryError", queryError ?: JSONObject.NULL)
            })
        }

        return newFixedLengthResponse(Response.Status.OK, "application/json", out.toString()).apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    private fun parseBatterySwitchIp(session: IHTTPSession): String {
        return session.parms["ip"]?.trim().orEmpty().ifBlank {
            try {
                val files = HashMap<String, String>()
                session.parseBody(files)
                val raw = files["postData"] ?: session.parms["postData"] ?: ""
                if (raw.isBlank()) "" else JSONObject(raw).optString("ip", "").trim()
            } catch (_: Exception) {
                ""
            }
        }
    }

    private fun handleBatterySwitchState(session: IHTTPSession): Response {
        val host = parseBatterySwitchIp(session)
        if (host.isBlank()) {
            return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json", JSONObject().put("ok", false).put("error", "Missing ip").toString())
        }
        return try {
            val raw = tasmotaCommand(host, "Power")
            val power = normalizedPower(raw)
            if (power != null) recordSwitchState(power)
            val out = JSONObject().put("ok", true).put("power", power).put("raw", raw)
            newFixedLengthResponse(Response.Status.OK, "application/json", out.toString())
        } catch (e: Exception) {
            val out = JSONObject().put("ok", false).put("error", e.message ?: "Switch query failed")
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", out.toString())
        }
    }

    private fun handleBatterySwitchAction(session: IHTTPSession, command: String, fallbackPower: String): Response {
        val host = parseBatterySwitchIp(session)
        if (host.isBlank()) {
            return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json", JSONObject().put("ok", false).put("error", "Missing ip").toString())
        }
        return try {
            val raw = tasmotaCommand(host, command)
            val power = normalizedPower(raw) ?: fallbackPower
            recordSwitchState(power)
            // Allow next automation cycle to re-evaluate immediately after a manual action.
            lastAutomationActionAtMs = 0L
            automationLogger.log("manual_switch", JSONObject()
                .put("host", host)
                .put("command", command)
                .put("power", power)
                .put("ok", true))
            val out = JSONObject().put("ok", true).put("power", power).put("raw", raw)
            newFixedLengthResponse(Response.Status.OK, "application/json", out.toString())
        } catch (e: Exception) {
            automationLogger.log("manual_switch", JSONObject()
                .put("host", host)
                .put("command", command)
                .put("ok", false)
                .put("err", e.message ?: e.javaClass.simpleName))
            val out = JSONObject().put("ok", false).put("error", e.message ?: "Switch command failed")
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", out.toString())
        }
    }

    private fun handlePostWake(): Response {
        broadcastClocksUpdate()
        onWakeRequestedListener?.invoke()
        return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"ok\":true}").apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    private fun handlePostSleep(): Response {
        broadcastClocksUpdate()
        onSleepRequestedListener?.invoke()
        return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"ok\":true}").apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    // ---------------- URL ----------------

    private fun handleGetUrl(): Response {
        val url = lanUrlProvider() ?: "http://127.0.0.1:$port/"
        val json = JSONObject().put("url", url).toString()
        return newFixedLengthResponse(Response.Status.OK, "application/json", json).apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    private fun getBroadcastTargets(): List<InetAddress> {
        val targets = linkedSetOf(InetAddress.getByName("255.255.255.255"))
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val broadcast = iface.interfaceAddresses
                    ?.asSequence()
                    ?.mapNotNull { it.broadcast }
                    ?.firstOrNull()
                if (broadcast != null) {
                    targets.add(broadcast)
                    continue
                }
                val addr = iface.inetAddresses
                    ?.toList()
                    ?.firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }
                val mask = iface.interfaceAddresses
                    ?.asSequence()
                    ?.mapNotNull { it.networkPrefixLength.takeIf { it in 0..32 } }
                    ?.firstOrNull()
                if (addr is java.net.Inet4Address && mask != null) {
                    val ip = addr.address
                    val prefix = mask.toInt()
                    val maskBits = if (prefix == 0) 0 else -1 shl (32 - prefix)
                    val broadcastBytes = ByteArray(4)
                    for (i in 0 until 4) {
                        val shift = 24 - i * 8
                        val ipOctet = ip[i].toInt() and 0xff
                        val maskOctet = (maskBits shr shift) and 0xff
                        broadcastBytes[i] = ((ipOctet and maskOctet) or (maskOctet.inv() and 0xff)).toByte()
                    }
                    targets.add(InetAddress.getByAddress(broadcastBytes))
                }
            }
        } catch (_: Exception) {
        }
        return targets.toList()
    }

    // ---------------- SSE ----------------

    /**
     * Streams server-sent events to a single client. Backed by a
     * LinkedBlockingQueue so that writes from arbitrary request threads can
     * be safely funnelled into a single chunked HTTP response without the
     * "Write end dead" pitfalls of PipedInputStream/PipedOutputStream.
     */
    private class SseClient : InputStream() {
        private val queue = LinkedBlockingQueue<ByteArray>()
        private val pendingBytes = java.util.concurrent.atomic.AtomicInteger(0)
        private var current: ByteArray? = null
        private var pos = 0
        @Volatile private var closed = false

        fun offer(data: ByteArray): Boolean {
            if (closed || data.isEmpty()) return false
            val queued = pendingBytes.addAndGet(data.size)
            if (queued > MAX_SSE_QUEUE_BYTES) {
                pendingBytes.addAndGet(-data.size)
                close()
                return false
            }
            val ok = queue.offer(data)
            if (!ok) pendingBytes.addAndGet(-data.size)
            return ok
        }

        fun isClosed(): Boolean = closed

        private fun dequeueChunk(timeoutSeconds: Long): ByteArray? {
            val next = try {
                queue.poll(timeoutSeconds, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            } ?: return null
            if (next.isNotEmpty()) {
                pendingBytes.addAndGet(-next.size)
            }
            return next
        }

        private fun ensureChunk(): Boolean {
            while (current == null || pos >= (current?.size ?: 0)) {
                if (closed && queue.isEmpty()) return false
                val next = dequeueChunk(30) ?: continue
                current = next
                pos = 0
            }
            return true
        }

        override fun read(): Int {
            if (!ensureChunk()) return -1
            val buf = current!!
            val b = buf[pos].toInt() and 0xFF
            pos++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!ensureChunk()) return -1
            val buf = current!!
            val n = minOf(len, buf.size - pos)
            System.arraycopy(buf, pos, b, off, n)
            pos += n
            return n
        }

        override fun close() {
            if (closed) return
            closed = true
            pendingBytes.set(0)
            queue.clear()
            queue.offer(ByteArray(0)) // unblock any pending poll
        }
    }

    private fun handleSse(): Response {
        pruneSseClients()
        val client = SseClient()
        sseClients.add(client)

        // Opening comment + initial snapshot.
        client.offer(": connected\n\n".toByteArray())
        val snapshot = publicStateSnapshot().toString()
        client.offer("event: snapshot\ndata: $snapshot\n\n".toByteArray())

        val r = newChunkedResponse(Response.Status.OK, "text/event-stream", client)
        r.addHeader("Cache-Control", "no-cache")
        r.addHeader("Connection", "keep-alive")
        r.addHeader("X-Accel-Buffering", "no")
        return r
    }

    private fun broadcast(key: String, value: String?) {
        val payload = JSONObject().apply {
            put("key", key)
            if (value == null) put("value", JSONObject.NULL) else put("value", value)
        }.toString()
        val bytes = "event: state\ndata: $payload\n\n".toByteArray()
        for (c in sseClients.toList()) {
            if (!c.offer(bytes)) {
                try { c.close() } catch (_: Exception) {}
                sseClients.remove(c)
            }
        }
    }

    private fun broadcastClocksUpdate() {
        val bytes = "event: clocks\ndata: \n\n".toByteArray()
        for (c in sseClients.toList()) {
            if (!c.offer(bytes)) {
                try { c.close() } catch (_: Exception) {}
                sseClients.remove(c)
            }
        }
    }

    private fun pruneSseClients() {
        for (c in sseClients.toList()) {
            if (c.isClosed()) sseClients.remove(c)
        }
    }

    override fun stop() {
        stopUdpDiscovery()
        stopP2pServer()
        try { syncExecutor.shutdownNow() } catch (_: Exception) {}
        try { heartbeat.shutdownNow() } catch (_: Exception) {}
        for (c in sseClients) try { c.close() } catch (_: IOException) {}
        sseClients.clear()
        super.stop()
    }

    // ---------------- assets ----------------

    private fun serveAsset(uriIn: String): Response {
        val path = if (uriIn == "/" || uriIn.isEmpty()) "/index.html" else uriIn
        val assetPath = "web$path"

        // Inject bridge into the main page.
        if (path == "/index.html") {
            val bytes = readAsset(assetPath)
                ?: return newFixedLengthResponse(
                    Response.Status.NOT_FOUND, "text/plain", "not found: $assetPath"
                )
            val injected = String(bytes, Charsets.UTF_8).replace(
                "</head>",
                "<script src=\"/qrcode.min.js\"></script>" +
                    "<script src=\"/remote-bridge.js\"></script></head>"
            )
            return newFixedLengthResponse(
                Response.Status.OK, "text/html; charset=utf-8", injected
            ).apply { addHeader("Cache-Control", "no-store") }
        }

        return try {
            val ins = context.assets.open(assetPath)
            newChunkedResponse(Response.Status.OK, mimeFor(path), ins)
        } catch (e: IOException) {
            newFixedLengthResponse(
                Response.Status.NOT_FOUND, "text/plain", "not found: $assetPath"
            )
        }
    }

    private fun rootAssetResponse(assetPath: String, mime: String): Response {
        val bytes = readAsset(assetPath)
            ?: return newFixedLengthResponse(
                Response.Status.NOT_FOUND, "text/plain", "missing $assetPath"
            )
        return newFixedLengthResponse(
            Response.Status.OK, mime, String(bytes, Charsets.UTF_8)
        ).apply { addHeader("Cache-Control", "no-store") }
    }

    private fun readAsset(assetPath: String): ByteArray? = try {
        context.assets.open(assetPath).use { it.readBytes() }
    } catch (e: IOException) {
        null
    }

    private fun mimeFor(path: String): String = when {
        path.endsWith(".html") -> "text/html; charset=utf-8"
        path.endsWith(".css") -> "text/css"
        path.endsWith(".js") || path.endsWith(".mjs") -> "application/javascript"
        path.endsWith(".json") -> "application/json"
        path.endsWith(".svg") -> "image/svg+xml"
        path.endsWith(".png") -> "image/png"
        path.endsWith(".jpg") || path.endsWith(".jpeg") -> "image/jpeg"
        path.endsWith(".gif") -> "image/gif"
        path.endsWith(".woff") -> "font/woff"
        path.endsWith(".woff2") -> "font/woff2"
        path.endsWith(".ttf") -> "font/ttf"
        path.endsWith(".otf") -> "font/otf"
        path.endsWith(".eot") -> "application/vnd.ms-fontobject"
        else -> "application/octet-stream"
    }

    private enum class ActivityType { APP, SCREEN }
    private data class ActivityEvent(val timestampMs: Long, val isActive: Boolean, val type: ActivityType)

    fun notifyAppResumed() {
        activityEvents.add(ActivityEvent(System.currentTimeMillis(), true, ActivityType.APP))
        trimActivityEvents()
        saveActivityEventsAsync()
    }

    fun notifyAppPaused() {
        activityEvents.add(ActivityEvent(System.currentTimeMillis(), false, ActivityType.APP))
        trimActivityEvents()
        saveActivityEventsAsync()
    }

    private fun lastActivityTimestamp(type: ActivityType, active: Boolean): Long? {
        return activityEvents.toList().asReversed().firstOrNull { it.type == type && it.isActive == active }?.timestampMs
    }

    private fun loadActivityEvents() {
        try {
            if (!activityFile.exists()) return
            val arr = JSONArray(activityFile.readText())
            val cutoff = System.currentTimeMillis() - batteryRetentionMs
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val ts = obj.getLong("ts")
                if (ts < cutoff - 3_600_000L) continue // skip events older than retention+1h
                val type = try { ActivityType.valueOf(obj.getString("type")) } catch (e: Exception) { ActivityType.SCREEN }
                activityEvents.add(ActivityEvent(ts, obj.getBoolean("active"), type))
            }
            Log.i(TAG, "Loaded ${activityEvents.size} activity events from disk")
        } catch (e: Exception) { Log.w(TAG, "Could not load activity events", e) }
    }

    private fun saveActivityEvents() {
        try {
            val arr = JSONArray()
            activityEvents.toList().forEach { ev ->
                arr.put(JSONObject().put("ts", ev.timestampMs).put("active", ev.isActive).put("type", ev.type.name))
            }
            activityFile.writeText(arr.toString())
        } catch (e: Exception) { Log.w(TAG, "Could not save activity events", e) }
    }

    private fun saveActivityEventsAsync() { heartbeat.execute { saveActivityEvents() } }

    private fun trimActivityEvents() {
        val cutoff = System.currentTimeMillis() - batteryRetentionMs
        val snapshot = activityEvents.toList()
        // Keep one anchor event per type before the cutoff for continuity
        val appAnchor = snapshot.indexOfLast { it.type == ActivityType.APP && it.timestampMs <= cutoff }
        val screenAnchor = snapshot.indexOfLast { it.type == ActivityType.SCREEN && it.timestampMs <= cutoff }
        val keepFrom = maxOf(0, minOf(
            if (appAnchor > 0) appAnchor else Int.MAX_VALUE,
            if (screenAnchor > 0) screenAnchor else Int.MAX_VALUE
        ))
        if (keepFrom > 0 && keepFrom != Int.MAX_VALUE) activityEvents.subList(0, keepFrom).clear()
    }

    private fun computeActiveFraction(bucketStart: Long, bucketEnd: Long, type: ActivityType): Double {
        val events = activityEvents.filter { it.type == type }
        if (events.isEmpty()) return 0.0
        var stateAtStart = false
        for (ev in events) { if (ev.timestampMs <= bucketStart) stateAtStart = ev.isActive else break }
        var segStart = bucketStart; var currentState = stateAtStart; var activeDuration = 0L
        for (ev in events) {
            if (ev.timestampMs <= bucketStart) continue
            if (ev.timestampMs >= bucketEnd) break
            if (currentState) activeDuration += ev.timestampMs - segStart
            segStart = ev.timestampMs; currentState = ev.isActive
        }
        if (currentState) activeDuration += bucketEnd - segStart
        return activeDuration.toDouble() / (bucketEnd - bucketStart)
    }

    private fun buildBatterySeries(bucketZeroMs: Long, bucketCount: Int, bucketMs: Long): List<Int?> {
        val points = batteryHistory.sortedBy { it.timestampMs }
        if (points.isEmpty()) return List(bucketCount) { null }
        val out = MutableList<Int?>(bucketCount) { null }
        var idx = 0
        var last: Int? = null
        while (idx < points.size && points[idx].timestampMs < bucketZeroMs) {
            last = points[idx].batteryPct
            idx++
        }
        for (i in 0 until bucketCount) {
            val t = bucketZeroMs + i * bucketMs
            while (idx < points.size && points[idx].timestampMs <= t) {
                last = points[idx].batteryPct
                idx++
            }
            out[i] = last
        }
        return out
    }

    private fun buildThresholdSeries(bucketZeroMs: Long, bucketCount: Int, bucketMs: Long, useOn: Boolean, fallback: Int): List<Int> {
        val points = thresholdHistory.sortedBy { it.timestampMs }
        val out = MutableList(bucketCount) { fallback }
        var idx = 0
        var last = fallback
        while (idx < points.size && points[idx].timestampMs < bucketZeroMs) {
            last = if (useOn) points[idx].thresholdOnPct else points[idx].thresholdOffPct
            idx++
        }
        for (i in 0 until bucketCount) {
            val t = bucketZeroMs + i * bucketMs
            while (idx < points.size && points[idx].timestampMs <= t) {
                last = if (useOn) points[idx].thresholdOnPct else points[idx].thresholdOffPct
                idx++
            }
            out[i] = last
        }
        return out
    }

    private fun buildSwitchSeries(bucketZeroMs: Long, bucketCount: Int, bucketMs: Long): List<Int> {
        val points = switchStateHistory.sortedBy { it.timestampMs }
        val out = MutableList(bucketCount) { 0 }
        if (points.isEmpty()) return out
        var idx = 0
        var last = 0
        while (idx < points.size && points[idx].timestampMs < bucketZeroMs) {
            last = if (points[idx].on != 0) 1 else 0
            idx++
        }
        for (i in 0 until bucketCount) {
            val t = bucketZeroMs + i * bucketMs
            while (idx < points.size && points[idx].timestampMs <= t) {
                last = if (points[idx].on != 0) 1 else 0
                idx++
            }
            out[i] = last
        }
        return out
    }

    private fun handleGetInfo(): Response {
        val now = System.currentTimeMillis()
        val infoIpAddress = resolveInfoIpAddress()
        val infoMacAddress = normalizeMacAddress(macAddressProvider() ?: "")
        val nowAppActive = activityEvents.filter { it.type == ActivityType.APP }.maxByOrNull { it.timestampMs }?.isActive ?: true
        val nowScreenAwake = !isScreenAsleep
        val powerManager = context.getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
        val batteryOptimizationIgnored = powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
        val lastAppResumeMs = lastActivityTimestamp(ActivityType.APP, true)
        val lastAppPauseMs = lastActivityTimestamp(ActivityType.APP, false)
        val lastScreenOnMs = lastActivityTimestamp(ActivityType.SCREEN, true)
        val lastScreenOffMs = lastActivityTimestamp(ActivityType.SCREEN, false)
        val bucketMs = batteryBucketMs
        val bucketCount = batteryMaxPoints
        val bucketZero = now - (bucketCount - 1) * bucketMs
        val appActive = (0 until bucketCount).map { i ->
            val bs = bucketZero + i * bucketMs
            computeActiveFraction(bs, bs + bucketMs, ActivityType.APP)
        }
        val screenAwake = (0 until bucketCount).map { i ->
            val bs = bucketZero + i * bucketMs
            computeActiveFraction(bs, bs + bucketMs, ActivityType.SCREEN)
        }
        val settings = getBatterySettingsFromState()
        sampleSelfBattery(now)
        val batterySamplesInWindow = batteryHistory
            .filter { it.timestampMs >= bucketZero && it.timestampMs <= now }
            .sortedBy { it.timestampMs }
        val batterySampleCount = batterySamplesInWindow.size
        val batteryFirstSampleMs = batterySamplesInWindow.firstOrNull()?.timestampMs
        val batteryLastSampleMs = batterySamplesInWindow.lastOrNull()?.timestampMs
        val batterySampleSpanMs = if (batterySampleCount > 0) {
            kotlin.math.max(bucketMs, (batteryLastSampleMs!! - batteryFirstSampleMs!!) + bucketMs)
        } else {
            0L
        }
        val battery = buildBatterySeries(bucketZero, bucketCount, bucketMs)
        val thresholdOn = buildThresholdSeries(bucketZero, bucketCount, bucketMs, true, settings.thresholdOnPct)
        val thresholdOff = buildThresholdSeries(bucketZero, bucketCount, bucketMs, false, settings.thresholdOffPct)
        val switchOn = buildSwitchSeries(bucketZero, bucketCount, bucketMs)
        val buildInfo = try {
            val bytes = context.assets.open("build_info.json").readBytes()
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (e: Exception) { JSONObject() }
        val buildTimeRaw = buildInfo.optString("buildTime", "unknown")
        val buildTimeDisplay = try {
            val parser = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
                .also { it.timeZone = java.util.TimeZone.getTimeZone("UTC") }
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
            val parsed = parser.parse(buildTimeRaw)
            if (parsed != null) fmt.format(parsed) else buildTimeRaw
        } catch (e: Exception) { buildTimeRaw }
        val uptimeMs = android.os.SystemClock.elapsedRealtime()
        fun fmtUptime(ms: Long): String {
            val totalS = ms / 1000; val m = totalS / 60 % 60; val h = totalS / 3600 % 24; val d = totalS / 86400
            return if (d > 0) "${d}d ${h}h ${m}m" else if (h > 0) "${h}h ${m}m" else "${m}m ${totalS % 60}s"
        }
        fun fmtAgo(timestampMs: Long?): String {
            if (timestampMs == null) return "never"
            val deltaMs = (now - timestampMs).coerceAtLeast(0L)
            val totalS = deltaMs / 1000
            val m = totalS / 60 % 60
            val h = totalS / 3600 % 24
            val d = totalS / 86400
            return if (d > 0) "${d}d ${h}h ${m}m ago" else if (h > 0) "${h}h ${m}m ago" else if (m > 0) "${m}m ${totalS % 60}s ago" else "${totalS % 60}s ago"
        }
        val deviceId = android.provider.Settings.Secure.getString(
            context.contentResolver, android.provider.Settings.Secure.ANDROID_ID)
        val serial = if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
            try { android.os.Build.getSerial() } catch (e: Exception) { "-" }
        } else { "-" }
        val attrs = JSONArray().apply {
            fun row(label: String, value: String) = put(JSONObject().put("label", label).put("value", value))
            val dm = android.util.DisplayMetrics().also {
                (context.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager)
                    .defaultDisplay.getRealMetrics(it)
            }
            row("Brand / Model", "${android.os.Build.BRAND}  /  ${android.os.Build.MODEL}")
            row("OS", "Android ${android.os.Build.VERSION.RELEASE}")
            row("IP Address", if (infoIpAddress.isNotBlank()) infoIpAddress else "-")
            row("MAC Address", if (infoMacAddress.isNotBlank()) infoMacAddress else "-")
            row("Resolution (w \u00d7 h)", "${dm.widthPixels} \u00d7 ${dm.heightPixels}")
            row("Density (DPI)", "${dm.densityDpi}")
            row("Serial", serial)
            row("Android ID", deviceId ?: "unknown")
            row("Build", buildTimeDisplay)
            row("Git commit", buildInfo.optString("gitCommit", "unknown"))
            row("Uptime", fmtUptime(uptimeMs))
            row("App uptime", fmtUptime(System.currentTimeMillis() - serverStartMs))
            row("Battery optimization", if (batteryOptimizationIgnored) "ignored" else "not ignored")
            row("Wi-Fi lock", if (wifiLockHeldProvider()) "held" else "not held")
            row("Last app resume", fmtAgo(lastAppResumeMs))
            row("Last app pause", fmtAgo(lastAppPauseMs))
            row("Last screen on", fmtAgo(lastScreenOnMs))
            row("Last screen off", fmtAgo(lastScreenOffMs))
            // Battery temperature
            val battIntent = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            val tempTenths = battIntent?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
            if (tempTenths != Int.MIN_VALUE) row("Battery temp", "%.1f \u00b0C".format(tempTenths / 10f))
            // RAM
            val am = context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val mi = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            val usedMb = (mi.totalMem - mi.availMem) / 1_048_576L
            val totalMb = mi.totalMem / 1_048_576L
            row("RAM used / total", "$usedMb / $totalMb MB")
            val appPssKb = try {
                am.getProcessMemoryInfo(intArrayOf(android.os.Process.myPid())).firstOrNull()?.totalPss ?: 0
            } catch (e: Exception) { 0 }
            row("App memory", if (appPssKb > 0) "${appPssKb / 1024} MB" else "-")
            // Wi-Fi RSSI
            val wm = context.applicationContext.getSystemService(android.content.Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            @Suppress("DEPRECATION") val rssi = wm?.connectionInfo?.rssi
            if (rssi != null && rssi != -127) {
                val bars = android.net.wifi.WifiManager.calculateSignalLevel(rssi, 5)
                row("Wi-Fi signal", "$rssi dBm  ($bars/4 bars)")
            }
        }
        val json = JSONObject().apply {
            put("attrs", attrs)
            put("serverStartMs", serverStartMs)
            put("nowMs", now)
            put("milliWatts", batteryMilliWattsProvider())
            put("power", JSONObject().apply {
                put("batteryOptimizationIgnored", batteryOptimizationIgnored)
                put("wifiLockHeld", wifiLockHeldProvider())
                put("appActive", nowAppActive)
                put("screenAwake", nowScreenAwake)
                put("lastAppResumeMs", lastAppResumeMs ?: JSONObject.NULL)
                put("lastAppPauseMs", lastAppPauseMs ?: JSONObject.NULL)
                put("lastScreenOnMs", lastScreenOnMs ?: JSONObject.NULL)
                put("lastScreenOffMs", lastScreenOffMs ?: JSONObject.NULL)
            })
            put("chart", JSONObject().apply {
                put("bucketMs", bucketMs)
                put("bucketZeroMs", bucketZero)
                put("appActive", JSONArray(appActive))
                put("screenAwake", JSONArray(screenAwake))
                put("battery", JSONArray(battery))
                put("thresholdOn", JSONArray(thresholdOn))
                put("thresholdOff", JSONArray(thresholdOff))
                put("switchOn", JSONArray(switchOn))
                put("batterySampleCount", batterySampleCount)
                put("batterySampleSpanMs", batterySampleSpanMs)
                put("batteryFirstSampleMs", batteryFirstSampleMs ?: JSONObject.NULL)
                put("batteryLastSampleMs", batteryLastSampleMs ?: JSONObject.NULL)
                put("nowBattery", batteryLevelProvider())
                put("nowThresholdOn", settings.thresholdOnPct)
                put("nowThresholdOff", settings.thresholdOffPct)
                put("nowAppActive", nowAppActive)
                put("nowScreenAwake", nowScreenAwake)
            })
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", json.toString()).apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    companion object {
        private const val TAG = "ClockServer"
        private const val PREF_KEY_LAST_INSTALL_MARKER = "last_install_marker"
        private const val MAX_SSE_QUEUE_BYTES = 256 * 1024

        // Per-client UI keys that must never live in server state — they describe a
        // single browser's local navigation and would otherwise be broadcast back to
        // other clients via snapshot/SSE and yank their open tab/position.
        private val PER_CLIENT_UI_KEYS = setOf(
            "screenClock_selectedTab",
            "screenClock_menuPosition",
            "screenClock_menuOpen"
        )
    }
}

object SntpClient {
    private const val NTP_PORT = 123
    private const val NTP_PACKET_SIZE = 48
    private const val OFFSET_1900_TO_1970 = 2208988800L
    private const val TAG = "SntpClient"

    fun getOffset(host: String, timeoutMs: Int = 3000): Long? {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply { soTimeout = timeoutMs }
            val address = InetAddress.getByName(host)
            val buffer = ByteArray(NTP_PACKET_SIZE)
            
            // Set LI = 0, VN = 3, Mode = 3 (Client)
            buffer[0] = 0x1B
            
            val t0 = System.currentTimeMillis()
            writeTimestamp(buffer, 40, t0) // Transmit timestamp
            
            val packet = DatagramPacket(buffer, buffer.size, address, NTP_PORT)
            socket.send(packet)
            
            val responsePacket = DatagramPacket(buffer, buffer.size)
            socket.receive(responsePacket)
            val t3 = System.currentTimeMillis()
            
            val t1 = readTimestamp(buffer, 32)
            val t2 = readTimestamp(buffer, 40)
            
            // Calculate RTT: (t3 - t0) - (t2 - t1)
            var rtt = (t3 - t0) - (t2 - t1)
            if (rtt < 0) rtt = t3 - t0
            
            val offset = ((t1 - t0) + (t2 - t3)) / 2
            Log.i(TAG, "NTP synchronization complete. RTT: ${rtt}ms, Offset: ${offset}ms")
            return offset
        } catch (e: Exception) {
            Log.w(TAG, "NTP sync to $host failed: ${e.message}")
            return null
        } finally {
            socket?.close()
        }
    }

    private fun writeTimestamp(buffer: ByteArray, offset: Int, timeMs: Long) {
        val seconds = timeMs / 1000L + OFFSET_1900_TO_1970
        val ms = timeMs % 1000L
        val fraction = (ms * 0x100000000L / 1000L)
        
        // Write seconds
        buffer[offset] = (seconds shr 24).toByte()
        buffer[offset + 1] = (seconds shr 16).toByte()
        buffer[offset + 2] = (seconds shr 8).toByte()
        buffer[offset + 3] = seconds.toByte()
        
        // Write fraction
        buffer[offset + 4] = (fraction shr 24).toByte()
        buffer[offset + 5] = (fraction shr 16).toByte()
        buffer[offset + 6] = (fraction shr 8).toByte()
        buffer[offset + 7] = fraction.toByte()
    }

    private fun readTimestamp(buffer: ByteArray, offset: Int): Long {
        val s0 = buffer[offset].toLong() and 0xFF
        val s1 = buffer[offset + 1].toLong() and 0xFF
        val s2 = buffer[offset + 2].toLong() and 0xFF
        val s3 = buffer[offset + 3].toLong() and 0xFF
        val seconds = (s0 shl 24) or (s1 shl 16) or (s2 shl 8) or s3

        val f0 = buffer[offset + 4].toLong() and 0xFF
        val f1 = buffer[offset + 5].toLong() and 0xFF
        val f2 = buffer[offset + 6].toLong() and 0xFF
        val f3 = buffer[offset + 7].toLong() and 0xFF
        val fraction = (f0 shl 24) or (f1 shl 16) or (f2 shl 8) or f3

        val ms = (fraction * 1000L) shr 32
        return (seconds - OFFSET_1900_TO_1970) * 1000L + ms
    }
}
