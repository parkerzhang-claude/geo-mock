package io.geosync.mock

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

enum class Phase { STOPPED, UNCONFIGURED, CONNECTING, LIVE, STALE, ERROR }

/** 0.3: a named point announced by the server; "default" = the server's own coordinates. */
data class Preset(val id: String, val name: String)

/** 0.3: user-started test run; times are elapsedRealtime ms. */
data class TestStatus(
    val runId: String, val round: Int, val rounds: Int, val step: Int, val steps: Int,
    val presetId: String, val nextSwitchAt: Long, val logFile: String,
)

/** Runtime state of the sync service; times are SystemClock.elapsedRealtime() ms. */
data class SyncState(
    val phase: Phase = Phase.STOPPED,
    val endpoint: String = "",
    val message: String = "未启动",
    val startedAt: Long = 0,
    val firstFixAt: Long = 0,
    val lastFixAt: Long = 0,
    val lat: Double? = null,
    val lon: Double? = null,
    val lines: Long = 0,
    val fixes: Long = 0,
    val connectMs: Long? = null,
    val reconnects: Int = 0,
    val providerReAdds: Int = 0,
    val presets: List<Preset> = emptyList(),   // as announced by the server on this connection
    val serverPreset: String? = null,          // last $PGEOS: what the server is streaming now
    val test: TestStatus? = null,
) {
    /** UNCONFIGURED rests like STOPPED: nothing connects and nothing retries. */
    val running get() = phase != Phase.STOPPED && phase != Phase.UNCONFIGURED
    /** Average publish rate since the first fix, Hz. */
    val rateHz: Double? get() =
        if (fixes < 2 || lastFixAt <= firstFixAt) null else (fixes - 1) * 1000.0 / (lastFixAt - firstFixAt)
}

object SyncRepo {
    private val _state = MutableStateFlow(SyncState())
    val state: StateFlow<SyncState> = _state
    fun update(f: (SyncState) -> SyncState) = _state.update(f)
    fun now() = SystemClock.elapsedRealtime()
}

data class Config(
    // 0.4: no address is built in. The user fills these in (Settings) before the first start; an
    // unconfigured start ends in Phase.UNCONFIGURED instead of connecting. See README for an example
    // NMEA TCP source (an OpenWrt box at 10.0.0.20:3001).
    val host: String = "",
    val port: Int = 3001,
    val staleSec: Int = 10,          // no valid fix for this long -> stop mocking (provider removed)
    val verboseLog: Boolean = false, // default: errors only (battery)
    val presetId: String = "default", // 0.3: point requested from the NMEA server (SEL) after every connect
    // 0.3.1: tried right after host fails, e.g. a loopback relay published by a tunnel app on the
    // phone when the main address is only reachable on the LAN. Empty = off.
    val backupHost: String = "",
)

private val Context.dataStore by preferencesDataStore("config")

object ConfigRepo {
    private val HOST = stringPreferencesKey("host")
    private val PORT = intPreferencesKey("port")
    private val STALE = intPreferencesKey("stale_sec")
    private val VERBOSE = booleanPreferencesKey("verbose_log")
    private val PRESET = stringPreferencesKey("preset_id")
    private val BACKUP_HOST = stringPreferencesKey("backup_host")
    private val CONFIG_VERSION = intPreferencesKey("config_version")
    // 0.2.3: true after the user starts sync, false after the user stops it; BootReceiver resumes when true.
    private val WANT_RUNNING = booleanPreferencesKey("want_running")

    /**
     * 0.4: builds up to 0.3.3 shipped built-in default addresses, and DataStore keeps them across an
     * in-place upgrade. Those values were never chosen by anyone, so drop them once; anything else the
     * user saved is kept. A user who really wants a legacy default types it again (it then survives,
     * because the migration runs only while config_version is unset). Safe to call repeatedly.
     */
    suspend fun migrate(ctx: Context) {
        ctx.dataStore.edit { p ->
            if ((p[CONFIG_VERSION] ?: 0) >= 1) return@edit
            if (p[HOST] == "10.0.0.1") p.remove(HOST)
            if (p[BACKUP_HOST] == "127.0.0.1") p.remove(BACKUP_HOST)
            p[CONFIG_VERSION] = 1
        }
    }

    suspend fun wantRunning(ctx: Context): Boolean = ctx.dataStore.data.first()[WANT_RUNNING] ?: false
    suspend fun setWantRunning(ctx: Context, v: Boolean) { ctx.dataStore.edit { it[WANT_RUNNING] = v } }

    fun flow(ctx: Context): Flow<Config> = ctx.dataStore.data.map { p ->
        val d = Config()
        Config(p[HOST] ?: d.host, p[PORT] ?: d.port, p[STALE] ?: d.staleSec, p[VERBOSE] ?: d.verboseLog,
            p[PRESET] ?: d.presetId, p[BACKUP_HOST] ?: d.backupHost)
    }

    suspend fun setPreset(ctx: Context, id: String) { ctx.dataStore.edit { it[PRESET] = id } }

    suspend fun save(ctx: Context, c: Config) {
        ctx.dataStore.edit { it[HOST] = c.host; it[PORT] = c.port; it[BACKUP_HOST] = c.backupHost; it[STALE] = c.staleSec; it[VERBOSE] = c.verboseLog }
        GLog.verbose = c.verboseLog
    }
}

/** Errors are always logged; info only when the user turns on verbose logging. */
object GLog {
    private const val TAG = "GeoMock"
    @Volatile var verbose = false
    fun e(msg: String, t: Throwable? = null) { Log.e(TAG, msg, t) }
    fun i(msg: String) { if (verbose) Log.i(TAG, msg) }
}
