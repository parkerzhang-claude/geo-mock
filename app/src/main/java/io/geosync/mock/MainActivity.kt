package io.geosync.mock

import android.Manifest
import android.app.AppOpsManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class MainViewModel(app: Application) : AndroidViewModel(app) {
    val sync: StateFlow<SyncState> = SyncRepo.state
    val config: StateFlow<Config?> = ConfigRepo.flow(app).stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init {
        // 0.4: drop a built-in default address left in DataStore by an upgrade from <= 0.3.3.
        viewModelScope.launch { ConfigRepo.migrate(app) }
    }

    fun save(c: Config) = viewModelScope.launch { ConfigRepo.save(getApplication(), c) }

    /** 0.3: remember the point; if running, switch now (server streams it on this connection). */
    fun select(id: String) = viewModelScope.launch {
        ConfigRepo.setPreset(getApplication(), id)
        if (sync.value.running) MockSyncService.select(getApplication(), id)
    }
    fun startTest(seq: List<String>, dwell: Int, rounds: Int) = MockSyncService.startTest(getApplication(), seq, dwell, rounds)
    fun stopTest() = MockSyncService.stopTest(getApplication())

    fun toggle(c: Config) = viewModelScope.launch {
        if (sync.value.running) MockSyncService.stop(getApplication())
        else { ConfigRepo.save(getApplication(), c); MockSyncService.start(getApplication()) }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val wanted = arrayOf(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) requestPermissions(wanted.toTypedArray(), 1)
        // 0.2.3: ask once per launch for "unrestricted battery" so OEM ROMs don't kill the socket / boot start
        if (!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:$packageName")))
            } catch (e: Exception) { GLog.e("battery exemption dialog unavailable", e) }
        }
        if (intent.getBooleanExtra("autostart", false) && !SyncRepo.state.value.running) MockSyncService.start(this)
        setContent {
            val dark = isSystemInDarkTheme()
            val scheme = if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            MaterialTheme(colorScheme = scheme) { Surface(Modifier.fillMaxSize()) { HomeScreen() } }
        }
    }
}

/** Ticks every second only while the screen is resumed (no background UI work). */
@Composable
private fun rememberNow(): Long {
    val owner = LocalLifecycleOwner.current
    var now by remember { mutableLongStateOf(SyncRepo.now()) }
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) { now = SyncRepo.now(); delay(1000) }
        }
    }
    return now
}

@Composable
fun HomeScreen(vm: MainViewModel = viewModel()) {
    val st by vm.sync.collectAsStateWithLifecycle()
    val saved by vm.config.collectAsStateWithLifecycle()
    val cfg = saved ?: return
    val now = rememberNow()
    var host by remember(cfg) { mutableStateOf(cfg.host) }
    var port by remember(cfg) { mutableStateOf(cfg.port.toString()) }
    var backup by remember(cfg) { mutableStateOf(cfg.backupHost) }
    val edited = Config(host.trim(), port.toIntOrNull() ?: 0, cfg.staleSec, cfg.verboseLog, cfg.presetId, backup.trim())
    val valid = edited.host.isNotEmpty() && edited.port in 1..65535

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column {
            Text("Geo Mock", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text("NETWORK LOCATION SYNC · V${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, letterSpacing = 1.sp)
        }
        HeroToggle(st, now, enabled = st.running || valid) { vm.toggle(edited) }
        LocationCard(st, now)
        PresetCard(st, cfg.presetId) { vm.select(it) }
        TestCard(st, now, { seq, d, r -> vm.startTest(seq, d, r) }) { vm.stopTest() }
        StatsGrid(st, now)
        SettingsCard(host, { host = it }, backup, { backup = it }, port, { port = it }, st.running, cfg, valid) { vm.save(it) }
        DiagnosticsCard(now)
        Text("模拟定位带系统 isMock 标记，不做隐藏。", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}


/** 0.3: points the server announced on this connection; choice is saved and re-requested after every reconnect. */
@Composable
private fun PresetCard(st: SyncState, savedId: String, onSelect: (String) -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("模拟地点", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            val testing = st.test != null
            val status = when {
                st.presets.isEmpty() -> "已保存：$savedId（连接服务器后显示地点列表）"
                testing -> "测试任务运行中，结束后恢复：$savedId"
                st.serverPreset == savedId -> "服务器已切换到：$savedId"
                else -> "正在切换到：$savedId（服务器当前：${st.serverPreset ?: "—"}）"
            }
            Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            st.presets.forEach { p ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .clickable(enabled = !testing) { onSelect(p.id) }.padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = p.id == savedId, onClick = { onSelect(p.id) }, enabled = !testing)
                    Text(p.name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    Text(p.id, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** 0.3: explicit, finite test run: tap points to build the order, pick dwell and rounds, start/stop by hand. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TestCard(st: SyncState, now: Long, onStart: (List<String>, Int, Int) -> Unit, onStop: () -> Unit) {
    val seq = remember { mutableStateListOf<String>() }
    var dwell by remember { mutableIntStateOf(30) }
    var rounds by remember { mutableIntStateOf(1) }
    val t = st.test
    ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("测试任务", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (t != null) {
                val left = ((t.nextSwitchAt - now) / 1000).coerceAtLeast(0)
                Text("第 ${t.round}/${t.rounds} 轮 · 第 ${t.step}/${t.steps} 个点 · 当前 ${t.presetId} · ${left} 秒后切换",
                    style = MaterialTheme.typography.bodyMedium)
                Text("日志：${t.logFile}", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(onClick = onStop, modifier = Modifier.fillMaxWidth()) { Text("停止测试") }
                return@Column
            }
            if (st.presets.isEmpty()) {
                Text("服务运行并连上服务器后可用。", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                return@Column
            }
            Text("依次点地点排出顺序：" + (if (seq.isEmpty()) "—" else seq.joinToString(" → ")),
                style = MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                st.presets.forEach { p -> AssistChip(onClick = { seq.add(p.id) }, label = { Text(p.id) }) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("每点停留", Modifier.weight(1f))
                listOf(10, 30, 60).forEach { v ->
                    FilterChip(dwell == v, { dwell = v }, label = { Text("${v}s") }, modifier = Modifier.padding(start = 6.dp))
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("轮数", Modifier.weight(1f))
                listOf(1, 3, 10).forEach { v ->
                    FilterChip(rounds == v, { rounds = v }, label = { Text("$v") }, modifier = Modifier.padding(start = 6.dp))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { seq.clear() }, enabled = seq.isNotEmpty()) { Text("清空") }
                Button(onClick = { onStart(seq.toList(), dwell, rounds) }, enabled = seq.isNotEmpty(),
                    modifier = Modifier.weight(1f)) { Text("开始测试") }
            }
            Text("日志写到 Download/GeoMock/，停止服务也会结束测试；重启手机不会自动续跑。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private data class PhaseLook(val title: String, val hint: String, val dot: Color)

@Composable
private fun phaseLook(p: Phase): PhaseLook = when (p) {
    Phase.UNCONFIGURED -> PhaseLook("NOT CONFIGURED", "先在下方「设置」里填写服务器地址", Color(0xFFFFB020))
    Phase.LIVE -> PhaseLook("SYNC ACTIVE", "点击停止模拟定位", Color(0xFF34C759))
    Phase.CONNECTING -> PhaseLook("CONNECTING", "正在连接，点击停止", Color(0xFFFFB020))
    Phase.STALE -> PhaseLook("DATA STALE", "数据中断，已暂停模拟；点击停止", Color(0xFFFF9500))
    Phase.ERROR -> PhaseLook("RETRYING", "连接异常，自动重连中；点击停止", Color(0xFFFF5A5F))
    Phase.STOPPED -> PhaseLook("SYNC OFF", "点击开始模拟定位", MaterialTheme.colorScheme.outline)
}

@Composable
private fun HeroToggle(st: SyncState, now: Long, enabled: Boolean, onClick: () -> Unit) {
    val look = phaseLook(st.phase)
    val active = st.running
    val bg = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
    val fg = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(bg)
            .clickable(enabled = enabled, onClick = onClick).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(84.dp).clip(CircleShape).background(look.dot.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(look.dot))
        }
        Spacer(Modifier.height(16.dp))
        Text(look.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = fg, letterSpacing = 1.sp)
        Text(look.hint, style = MaterialTheme.typography.bodyMedium, color = fg.copy(alpha = 0.8f))
        if (active) {
            Spacer(Modifier.height(8.dp))
            Text("运行时长 ${hms(now - st.startedAt)}", style = MaterialTheme.typography.labelLarge,
                fontFamily = FontFamily.Monospace, color = fg)
        }
    }
}

@Composable
private fun LocationCard(st: SyncState, now: Long) {
    ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(20.dp)) {
            Text("当前模拟位置", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(6.dp))
            if (st.lat == null || st.lon == null) {
                Text("—", style = MaterialTheme.typography.headlineMedium)
            } else {
                Text("%.5f, %.5f".format(st.lat, st.lon), style = MaterialTheme.typography.headlineSmall,
                    fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(4.dp))
            Text(st.message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun StatsGrid(st: SyncState, now: Long) {
    val age = if (st.lastFixAt == 0L) "—" else "%.1f 秒前".format((now - st.lastFixAt) / 1000.0)
    val items = listOf(
        "定位服务器" to st.endpoint.ifEmpty { "—" },
        "数据协议" to "NMEA / TCP",
        "更新频率" to (st.rateHz?.let { "%.1f Hz".format(it) } ?: "—"),
        "最后更新" to age,
        "定位类型" to "Mock Location",
        "接收报文" to "%,d".format(st.lines),
        "TCP 建连" to (st.connectMs?.let { "$it ms" } ?: "—"),
        "重连 / 自动恢复" to "${st.reconnects} / ${st.providerReAdds}",
    )
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { (k, v) -> StatCell(k, v, Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun StatCell(label: String, value: String, modifier: Modifier) {
    Column(modifier.clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surfaceContainer).padding(14.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun SettingsCard(
    host: String, onHost: (String) -> Unit, backup: String, onBackup: (String) -> Unit, port: String, onPort: (String) -> Unit,
    running: Boolean, cfg: Config, valid: Boolean, onSave: (Config) -> Unit,
) {
    ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("设置", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            OutlinedTextField(host, onHost, label = { Text("服务器地址") }, singleLine = true, enabled = !running,
                placeholder = { Text("10.0.0.20") },
                supportingText = { Text("NMEA (GGA/RMC) TCP 数据源的地址，例如局域网里的 OpenWrt 主机") },
                modifier = Modifier.fillMaxWidth())
            OutlinedTextField(backup, onBackup, label = { Text("备用地址（连不上主地址时用）") }, singleLine = true, enabled = !running,
                supportingText = { Text("主地址失败后立刻尝试；例如隧道客户端在本机发布的转发端口。留空 = 不用") },
                modifier = Modifier.fillMaxWidth())
            OutlinedTextField(port, onPort, label = { Text("端口") }, singleLine = true, enabled = !running,
                isError = !valid, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth())
            if (running) Text("运行中不可修改，先停止服务。", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("数据超时 ${cfg.staleSec} 秒", style = MaterialTheme.typography.bodyLarge)
                    Text("超过该时间没有有效定位就暂停模拟", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                listOf(5, 10, 30).forEach { s ->
                    FilterChip(selected = cfg.staleSec == s, enabled = !running, onClick = { onSave(cfg.copy(staleSec = s)) },
                        label = { Text("$s") }, modifier = Modifier.padding(start = 6.dp))
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("详细日志", style = MaterialTheme.typography.bodyLarge)
                    Text("默认只记录错误；打开会增加耗电", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(cfg.verboseLog, { onSave(cfg.copy(verboseLog = it)) })
            }
        }
    }
}

@Composable
private fun DiagnosticsCard(now: Long) {
    val ctx = LocalContext.current
    val mockOk = remember(now / 3000) { mockAllowed(ctx) }
    val notifOk = remember(now / 3000) { ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED }
    val locOk = remember(now / 3000) { ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED }
    val batteryOk = remember(now / 3000) { ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName) }
    ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("权限诊断", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            DiagRow("模拟位置应用", mockOk, "去设置") { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
            DiagRow("定位权限（谷歌融合定位模拟需要）", locOk, "去设置") {
                ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", ctx.packageName, null)))
            }
            DiagRow("通知权限", notifOk, "去设置") {
                ctx.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName))
            }
            DiagRow("电池不受限制（开机自启/后台不断线需要）", batteryOk, "去设置") {
                ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
            DiagRow("局域网访问（targetSdk 35 < 37，Android 17 的本地网络权限不适用；被厂商拦截时上方会提示）", true, null) {}
        }
    }
}

@Composable
private fun DiagRow(label: String, ok: Boolean, action: String?, onFix: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(if (ok) "✓" else "✗", color = if (ok) Color(0xFF34C759) else Color(0xFFFF5A5F), fontWeight = FontWeight.Bold,
            modifier = Modifier.width(24.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        if (!ok && action != null) TextButton(onClick = onFix) { Text(action) }
    }
}

private fun mockAllowed(ctx: Context): Boolean =
    ctx.getSystemService(AppOpsManager::class.java).unsafeCheckOpNoThrow(
        AppOpsManager.OPSTR_MOCK_LOCATION, ctx.applicationInfo.uid, ctx.packageName) == AppOpsManager.MODE_ALLOWED

private fun hms(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return "%02d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
}
