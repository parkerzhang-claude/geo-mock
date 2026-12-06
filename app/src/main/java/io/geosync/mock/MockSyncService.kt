package io.geosync.mock

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationManager
import android.location.provider.ProviderProperties
import android.os.IBinder
import android.os.SystemClock
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Foreground service: TCP NMEA client -> "gps" + "network" test providers, plus Google Play services fused
 * provider mock mode (otherwise Google apps blend real Wi-Fi/cell fixes with the mock and the position jumps).
 * Lifecycle: addTestProvider -> setTestProviderEnabled -> setTestProviderLocation ... -> removeTestProvider on stop
 * or when data goes stale. Locations keep the system mock flag (isMock=true); nothing hides it.
 */
class MockSyncService : Service() {
    companion object {
        const val ACTION_START = "io.geosync.mock.START"
        const val ACTION_STOP = "io.geosync.mock.STOP"
        const val ACTION_SELECT = "io.geosync.mock.SELECT"          // 0.3: extra "id"
        const val ACTION_TEST_START = "io.geosync.mock.TEST_START"  // 0.3: extras "seq" (String[]), "dwell", "rounds"
        const val ACTION_TEST_STOP = "io.geosync.mock.TEST_STOP"
        private const val CHANNEL = "sync"
        private const val NOTIF_ID = 1
        private val BACKOFF_SEC = intArrayOf(2, 4, 8, 15, 30)

        fun start(ctx: Context) =
            ctx.startForegroundService(Intent(ctx, MockSyncService::class.java).setAction(ACTION_START))
        fun stop(ctx: Context) =
            ctx.startService(Intent(ctx, MockSyncService::class.java).setAction(ACTION_STOP))
        fun select(ctx: Context, id: String) =
            ctx.startService(Intent(ctx, MockSyncService::class.java).setAction(ACTION_SELECT).putExtra("id", id))
        fun startTest(ctx: Context, seq: List<String>, dwellSec: Int, rounds: Int) =
            ctx.startService(Intent(ctx, MockSyncService::class.java).setAction(ACTION_TEST_START)
                .putExtra("seq", seq.toTypedArray()).putExtra("dwell", dwellSec).putExtra("rounds", rounds))
        fun stopTest(ctx: Context) =
            ctx.startService(Intent(ctx, MockSyncService::class.java).setAction(ACTION_TEST_STOP))
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var providerAdded = false
    @Volatile private var flpErrorLogged = false     // log a repeating per-second failure once (battery)
    private lateinit var lm: LocationManager
    private lateinit var flp: FusedLocationProviderClient
    private val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
    private var notifiedPhase: Phase? = null
    @Volatile private var out: OutputStream? = null       // socket output, for SEL lines
    @Volatile private var wantedPreset = "default"        // re-sent after every (re)connect
    private var testJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // user stop: do not resume after reboot
            scope.launch { ConfigRepo.setWantRunning(this@MockSyncService, false); stopSelf() }
            return START_NOT_STICKY
        }
        val action = intent?.action
        if (intent != null && (action == ACTION_SELECT || action == ACTION_TEST_START || action == ACTION_TEST_STOP)) {
            if (job == null) { stopSelf(); return START_NOT_STICKY }   // not running: UI already saved the choice
            when (action) {
                ACTION_SELECT -> intent.getStringExtra("id")?.let { id ->
                    if (testJob?.isActive != true) { wantedPreset = id; scope.launch { sendSel(id) } } }
                ACTION_TEST_START -> startTestRun(intent.getStringArrayExtra("seq")?.toList().orEmpty(),
                    intent.getIntExtra("dwell", 30), intent.getIntExtra("rounds", 1))
                ACTION_TEST_STOP -> testJob?.cancel()
            }
            return START_NOT_STICKY
        }
        startForeground(NOTIF_ID, buildNotification(SyncRepo.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        if (job == null) {
            lm = getSystemService(LocationManager::class.java)
            flp = LocationServices.getFusedLocationProviderClient(this)
            job = scope.launch {
                ConfigRepo.migrate(this@MockSyncService)
                val cfg = ConfigRepo.flow(this@MockSyncService).first()
                GLog.verbose = cfg.verboseLog
                // 0.4: no address configured (fresh install, or an upgrade that dropped a built-in
                // default). Every entry point lands here - app, tile, trampoline, boot - so stop
                // before any socket, error or backoff, and do not arm the boot resume.
                if (cfg.host.isBlank() && cfg.backupHost.isBlank()) {
                    GLog.e("no server address configured; not starting")
                    ConfigRepo.setWantRunning(this@MockSyncService, false)
                    SyncRepo.update { SyncState(phase = Phase.UNCONFIGURED,
                        message = "未配置服务器地址：打开 Geo Mock → 设置，填写服务器地址和端口") }
                    onStateChanged()
                    stopSelf()
                    return@launch
                }
                ConfigRepo.setWantRunning(this@MockSyncService, true)
                wantedPreset = cfg.presetId
                // backup-only configs are valid, so show the address that will actually be tried first
                val firstHost = cfg.host.ifBlank { cfg.backupHost }
                SyncRepo.update { SyncState(phase = Phase.CONNECTING, endpoint = "$firstHost:${cfg.port}",
                    message = "正在连接", startedAt = SyncRepo.now()) }
                onStateChanged()
                syncLoop(cfg)
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun CoroutineScope.syncLoop(cfg: Config) {
        var attempt = 0
        // 0.3.3: main address first, then backup. A VPN/TUN app can accept the TCP connect to a LAN
        // address itself and reset it later once the LAN is out of reach, so "connected" is not enough:
        // a host that ends without sending a single line counts as failed and the next host is tried at
        // once. After a session that received data, start from the main address again.
        // The service refuses to start with both fields empty, so this list always has at least one host.
        val hosts = listOf(cfg.host, cfg.backupHost).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        var idx = 0
        while (isActive) {
            val host = hosts[idx]
            var gotData = false
            try {
                val t0 = SystemClock.elapsedRealtime()
                Socket().use { s ->
                    socket = s
                    s.connect(InetSocketAddress(host, cfg.port), 5000)
                    s.soTimeout = cfg.staleSec * 1000                     // no line for staleSec -> stale
                    val label = if (host == cfg.host) "" else "（备用）"
                    SyncRepo.update { it.copy(endpoint = "$host:${cfg.port}$label",
                        connectMs = SystemClock.elapsedRealtime() - t0, message = "TCP 已连接$label，等待定位数据",
                        presets = emptyList(), serverPreset = null) }
                    onStateChanged()
                    GLog.i("connected $host:${cfg.port}")
                    out = s.getOutputStream()
                    sendSel(wantedPreset)
                    val reader = s.getInputStream().bufferedReader(Charsets.US_ASCII)
                    var lastFix = SyncRepo.now()
                    while (isActive) {
                        val line = reader.readLine() ?: break
                        gotData = true
                        SyncRepo.update { it.copy(lines = it.lines + 1) }
                        val preset = NmeaParser.preset(line)
                        if (preset != null) {
                            SyncRepo.update { it.copy(presets = it.presets + preset) }
                            continue
                        }
                        val serverSel = NmeaParser.selected(line)
                        if (serverSel != null) {
                            SyncRepo.update { it.copy(serverPreset = serverSel) }
                            if (TestLog.active) TestLog.row(SyncRepo.state.value, "SERVER_SWITCHED")
                            continue
                        }
                        val fix = NmeaParser.parse(line)
                        if (fix != null) {
                            if (publish(fix)) { lastFix = SyncRepo.now(); attempt = 0 }
                        } else if (SyncRepo.now() - lastFix > cfg.staleSec * 1000L) {
                            markStale("${cfg.staleSec} 秒内没有有效定位，已暂停模拟定位")
                        }
                    }
                    if (isActive) markStale("数据源断开，已暂停模拟定位")
                }
                out = null
            } catch (e: SocketTimeoutException) {
                if (isActive) markStale("${cfg.staleSec} 秒没有收到数据，已暂停模拟定位")
            } catch (e: SecurityException) {
                GLog.e("mock location not allowed", e)
                SyncRepo.update { it.copy(phase = Phase.ERROR, message = "未授权：开发者选项 → 选择模拟位置信息应用 → Geo Mock") }
                onStateChanged()
                stopSelf()
                return
            } catch (e: Exception) {
                if (!isActive) return
                GLog.e("connect/read failed", e)
                removeProvider()
                SyncRepo.update { it.copy(phase = Phase.ERROR, message = connectError(e)) }
                onStateChanged()
            }
            if (!isActive) return
            if (!gotData && idx < hosts.lastIndex) {
                GLog.e("no data from $host:${cfg.port}, trying ${hosts[idx + 1]}")
                idx++
                continue
            }
            idx = 0
            val wait = BACKOFF_SEC[minOf(attempt, BACKOFF_SEC.size - 1)]
            attempt++
            SyncRepo.update { it.copy(reconnects = it.reconnects + 1, message = it.message.substringBefore("，") + "，$wait 秒后重连") }
            delay(wait * 1000L)
            SyncRepo.update { it.copy(phase = if (it.phase == Phase.LIVE) Phase.LIVE else Phase.CONNECTING) }
            onStateChanged()
        }
    }

    /** 0.3: ask the server for a preset on this connection. Servers without presets ignore it. */
    private fun sendSel(id: String) {
        val o = out ?: return  // not connected: sent after the next connect
        try { synchronized(this) { o.write("SEL $id\n".toByteArray(Charsets.US_ASCII)); o.flush() } }
        catch (e: IOException) { GLog.e("send SEL $id failed (reconnect will resend)", e) }
    }

    /** 0.3: user-started test run; Stop (test or service) cancels it; not resumed after reboot. */
    private fun startTestRun(seq: List<String>, dwellSec: Int, rounds: Int) {
        if (testJob?.isActive == true || seq.isEmpty() || dwellSec < 1 || rounds < 1) return
        testJob = scope.launch {
            val saved = ConfigRepo.flow(this@MockSyncService).first().presetId
            val runId = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
            val file = TestLog.open(this@MockSyncService, runId) ?: "（日志文件创建失败，见 logcat）"
            var finished = false
            try {
                for (r in 1..rounds) for ((i, id) in seq.withIndex()) {
                    wantedPreset = id
                    sendSel(id)
                    SyncRepo.update { it.copy(test = TestStatus(runId, r, rounds, i + 1, seq.size, id,
                        SyncRepo.now() + dwellSec * 1000L, file)) }
                    TestLog.row(SyncRepo.state.value, if (r == 1 && i == 0) "START" else "STEP")
                    delay(dwellSec * 1000L)
                }
                finished = true
            } finally {
                TestLog.row(SyncRepo.state.value, if (finished) "END" else "STOPPED")
                TestLog.close()
                wantedPreset = saved
                sendSel(saved)
                SyncRepo.update { it.copy(test = null) }
            }
        }
    }

    /** Turn "the OS refused the socket" into an actionable hint; other errors keep the raw message. */
    private fun connectError(e: Exception): String {
        val raw = e.message ?: e.javaClass.simpleName
        return if (raw.contains("EPERM") || raw.contains("EACCES") || raw.contains("Permission denied") ||
            raw.contains("Operation not permitted"))
            "连接失败：系统/厂商拦截了本应用联网（$raw）。到 设置 → 应用 → Geo Mock → 移动数据和 WLAN / 联网控制 打开，并关闭后台数据限制"
        else "连接失败：$raw"
    }

    private fun addProvider() {
        for (p in providers) addOne(p)
        // Claude 2026-12-04: location permission can be revoked at any time -> FLP may throw instead of failing the Task.
        try { flp.setMockMode(true).addOnFailureListener { GLog.e("FLP setMockMode(true) failed", it) } }
        catch (e: SecurityException) { GLog.e("FLP setMockMode(true) denied", e) }
        providerAdded = true
    }

    private fun addOne(p: String) {
        lm.addTestProvider(p, ProviderProperties.Builder()
            .setHasSatelliteRequirement(p == LocationManager.GPS_PROVIDER)
            .setAccuracy(ProviderProperties.ACCURACY_FINE)
            .setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
            .setHasAltitudeSupport(true).setHasSpeedSupport(true).setHasBearingSupport(true)
            .build())
        lm.setTestProviderEnabled(p, true)
    }

    private fun removeProvider() {
        if (!providerAdded) return
        providerAdded = false
        // Exiting FLP mock mode clears mock fixes from its cache (Google docs); always do it on stop / stale.
        try { flp.setMockMode(false).addOnFailureListener { GLog.e("FLP setMockMode(false) failed", it) } }
        catch (e: SecurityException) { GLog.e("FLP setMockMode(false) denied", e) }
        for (p in providers) {
            try { lm.removeTestProvider(p) }
            catch (e: IllegalArgumentException) { /* already removed by the system or another app */ }
            catch (e: SecurityException) { GLog.e("removeTestProvider $p denied", e) }
        }
    }

    private fun locationFor(p: String, f: NmeaParser.Fix) = Location(p).apply {
        latitude = f.lat; longitude = f.lon; accuracy = 5f
        f.altitude?.let { altitude = it }
        f.speedMps?.let { speed = it }
        f.bearing?.let { bearing = it }
        time = System.currentTimeMillis()
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    }

    /** Returns true when the location reached the system. Throws SecurityException if mock permission is gone. */
    private fun publish(f: NmeaParser.Fix): Boolean {
        if (!providerAdded) addProvider()
        for (p in providers) {
            val loc = locationFor(p, f)
            try {
                lm.setTestProviderLocation(p, loc)
            } catch (e: IllegalArgumentException) {
                // "<p> provider is not a test provider": something removed our provider (mock app re-selected,
                // another mock app quit). Re-register once and retry.
                GLog.e("test provider $p removed externally, re-adding", e)
                addOne(p)
                lm.setTestProviderLocation(p, loc)
                SyncRepo.update { it.copy(providerReAdds = it.providerReAdds + 1) }
            }
        }
        try {
            flp.setMockLocation(locationFor(LocationManager.GPS_PROVIDER, f))
                .addOnFailureListener { if (!flpErrorLogged) { flpErrorLogged = true; GLog.e("FLP setMockLocation failed", it) } }
        } catch (e: SecurityException) { if (!flpErrorLogged) { flpErrorLogged = true; GLog.e("FLP setMockLocation denied", e) } }
        val now = SyncRepo.now()
        SyncRepo.update {
            it.copy(phase = Phase.LIVE, message = "正在推送模拟定位", lat = f.lat, lon = f.lon, fixes = it.fixes + 1,
                lastFixAt = now, firstFixAt = if (it.firstFixAt == 0L) now else it.firstFixAt)
        }
        if (TestLog.active && f.altitude == null && f.speedMps != null) TestLog.row(SyncRepo.state.value, "FIX") // RMC only: 1 row/s
        onStateChanged()
        return true
    }

    private fun markStale(msg: String) {
        removeProvider()
        SyncRepo.update { it.copy(phase = Phase.STALE, message = msg) }
        onStateChanged()
    }

    /** Notification and tile are refreshed only when the phase changes (battery). */
    private fun onStateChanged() {
        val st = SyncRepo.state.value
        if (st.phase == notifiedPhase) return
        notifiedPhase = st.phase
        GLog.i("phase ${st.phase}: ${st.message}")
        if (TestLog.active) TestLog.row(st, "PHASE ${st.phase}: ${st.message}")
        if (st.running) getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(st))
        TileService.requestListeningState(this, ComponentName(this, GeoTileService::class.java))
    }

    private fun buildNotification(st: SyncState): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "模拟定位服务", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, MockSyncService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        val title = when (st.phase) {
            Phase.UNCONFIGURED -> "Geo Mock 未配置"
            Phase.LIVE -> "模拟定位服务运行中"
            Phase.CONNECTING -> "正在连接定位服务器"
            Phase.STALE -> "定位数据中断，已暂停模拟"
            Phase.ERROR -> "连接异常，正在重试"
            Phase.STOPPED -> "Geo Mock"
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_geo)
            .setContentTitle(title)
            .setContentText("${st.endpoint} · NMEA / TCP")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "查看详情", open).build())
            .addAction(Notification.Action.Builder(null, "停止服务", stop).build())
            .setOngoing(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    override fun onDestroy() {
        testJob?.cancel()
        job?.cancel()
        scope.cancel()
        try { socket?.close() } catch (e: Exception) { GLog.e("socket close", e) }
        if (::lm.isInitialized) removeProvider()
        SyncRepo.update { it.copy(phase = Phase.STOPPED, message = "已停止") }
        TileService.requestListeningState(this, ComponentName(this, GeoTileService::class.java))
        super.onDestroy()
    }
}
