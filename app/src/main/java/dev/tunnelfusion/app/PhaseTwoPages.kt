package dev.tunnelfusion.app

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.tunnelfusion.AppRouting
import dev.tunnelfusion.FusionVpn
import dev.tunnelfusion.ProxyRoutingMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal enum class ProxyPage(val title: String) {
    Groups("策略与节点"), Profiles("订阅配置"), Connections("活跃连接"),
}

@Composable
internal fun <T> visibleSnapshot(
    enabled: Boolean, initial: T, interval: Long = 1000, revision: Any? = null, load: suspend () -> T,
): State<T> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return produceState(initial, enabled, lifecycle, revision) {
        if (!enabled) {
            value = initial
            return@produceState
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                try {
                    value = load()
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // Keep the last complete snapshot across a transient core transition.
                }
                if (interval <= 0) break
                delay(interval)
            }
        }
    }
}

internal fun JSONArray.rows() = List(length()) { optJSONObject(it) }.filterNotNull()
private fun JSONArray.strings() = List(length()) { optString(it) }.filter(String::isNotEmpty)
private fun JSONObject.rows(key: String) = optJSONArray(key)?.rows().orEmpty()
private fun JSONObject.strings(key: String) = optJSONArray(key)?.strings().orEmpty()

internal fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024L * 1024 -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024))
    else -> String.format(Locale.ROOT, "%.1f GiB", bytes / (1024.0 * 1024 * 1024))
}

@Composable
internal fun ProxyTools(
    tab: ProxyPage, setTab: (ProxyPage) -> Unit, settings: HostSettings, running: Boolean, proxyRunning: Boolean,
    blocked: Boolean, notice: String?, proxyRevision: Int, model: HostModel, authorize: (Intent) -> Unit,
) {
    Segmented(ProxyPage.entries.map { it to it.title }, tab, select = setTab)
    when (tab) {
        ProxyPage.Groups -> GroupPage(settings, proxyRunning, blocked, proxyRevision, model, authorize)
        ProxyPage.Profiles -> ProfilePage(settings, proxyRunning, blocked, notice, model, authorize)
        ProxyPage.Connections -> ConnectionsPage(running, blocked, model)
    }
}

@Composable
private fun GroupPage(
    settings: HostSettings, running: Boolean, blocked: Boolean, revision: Int,
    model: HostModel, authorize: (Intent) -> Unit,
) {
    val groups by visibleSnapshot(running, emptyList(), interval = 2000, revision = revision) {
        JSONArray(FusionVpn.proxyGroups()).rows()
    }
    var selectedGroup by rememberSaveable { mutableStateOf("") }
    Text("转发模式", style = MaterialTheme.typography.titleMedium)
    Segmented(
        listOf(
            ProxyRoutingMode.FOLLOW_PROFILE to "跟随订阅", ProxyRoutingMode.RULE to "规则",
            ProxyRoutingMode.GLOBAL to "全局", ProxyRoutingMode.DIRECT to "直连",
        ),
        settings.routingMode, !blocked,
    ) { model.setRoutingMode(it, authorize) }
    Hairline()
    if (!running) {
        Text("开启公网代理后可以查看并选择策略组。", color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    if (groups.isEmpty()) {
        Text("当前配置没有可显示的策略组。", color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val group = groups.firstOrNull { it.optString("name") == selectedGroup } ?: groups.first()
    val name = group.optString("name")
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            groups.forEach { item ->
                val groupName = item.optString("name")
                val active = groupName == name
                Box(
                    Modifier.background(if (active) Proxy else MaterialTheme.colorScheme.surfaceVariant, CircleShape)
                        .selectable(active, role = Role.Tab, onClick = { selectedGroup = groupName })
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(if (groupName == "GLOBAL") "全局出口" else groupName,
                        color = if (active) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium, maxLines = 1)
                }
            }
        }
        Capsule("测速", !blocked, Proxy) { model.testProxyGroup(name) }
    }
    proxyExitLabel(group)?.takeIf { group.optString("exit").isNotBlank() }?.let {
        Text("当前出口  $it", color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall)
    }
    Column(Modifier.fillMaxWidth()) {
        Hairline()
        group.rows("proxies").forEach { proxy ->
            val member = proxy.optString("name")
            val selected = member == group.optString("now")
            val delay = proxy.optInt("delayMs")
            Row(
                Modifier.fillMaxWidth().background(if (selected) Proxy.copy(alpha = 0.09f) else Color.Transparent)
                    .selectable(selected, enabled = !blocked && !selected && group.optBoolean("selectable"),
                        role = Role.RadioButton, onClick = { model.chooseProxy(name, member) })
                    .padding(horizontal = 9.dp, vertical = 11.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.width(4.dp).height(22.dp).background(if (selected) Proxy else Color.Transparent, CircleShape))
                Column(Modifier.weight(1f)) {
                    Text(member, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(proxy.optString("type"), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (delay > 0) Text("$delay ms", color = Mesh, style = MaterialTheme.typography.labelMedium.merge(NumericText))
                else if (selected) Text("当前", color = Proxy, style = MaterialTheme.typography.labelMedium)
            }
            Hairline()
        }
    }

}

@Composable
private fun ConnectionsPage(running: Boolean, blocked: Boolean, model: HostModel) {
    var paused by rememberSaveable { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf("") }
    val rows by visibleSnapshot(running && !paused, emptyList()) {
        JSONArray(FusionVpn.connectionsSnapshot()).rows()
    }
    var frozen by remember { mutableStateOf(emptyList<JSONObject>()) }
    var confirm by rememberSaveable { mutableStateOf(false) }
    val shown = if (paused && running) frozen else rows
    OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), label = { Text("搜索连接") }, singleLine = true)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = {
            if (!paused) frozen = rows
            paused = !paused
        }, enabled = running) { Text(if (paused) "继续刷新" else "暂停刷新") }
        TextButton(onClick = { confirm = true }, enabled = !blocked && shown.isNotEmpty()) { Text("关闭全部连接") }
    }
    val filtered = shown.filter { row ->
        listOf(row.optString("target"), row.optString("rule"), row.strings("chains").joinToString(" "))
            .any { it.contains(search.trim(), ignoreCase = true) }
    }
    if (filtered.isEmpty()) Text("没有匹配的连接。", color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (filtered.size > 100) Text("显示前 100 条，请搜索以缩小范围。", style = MaterialTheme.typography.bodySmall)
    Column(Modifier.fillMaxWidth()) {
        Hairline()
        filtered.take(100).forEach { connection ->
            val (channel, tint) = when (connection.optString("channel")) {
                "tailnet" -> "组网" to Mesh
                "direct" -> "直连" to MaterialTheme.colorScheme.onSurfaceVariant
                else -> "代理" to Proxy
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Box(Modifier.width(3.dp).height(36.dp).background(tint, CircleShape))
                Column(Modifier.weight(1f)) {
                    Text(connection.optString("target"), style = MaterialTheme.typography.titleSmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val total = formatBytes(connection.optLong("upload") + connection.optLong("download"))
                    Text("$channel · ${connection.optString("network").uppercase()} · $total",
                        style = MaterialTheme.typography.bodySmall.merge(NumericText), color = tint)
                    val detail = connection.strings("chains").joinToString(" / ").ifBlank { connection.optString("rule") }
                    if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
                Capsule("断开", !blocked && running) { model.closeFlow(connection.optString("id")) }
            }
            Hairline()
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("关闭全部连接？") },
            text = { Text("当前连接会断开。VPN 与组网会继续运行。") },
            confirmButton = { TextButton(onClick = { confirm = false; model.closeFlow(null) }) { Text("关闭连接") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } },
        )
    }
}

internal fun proxyExitLabel(group: JSONObject): String? {
    val selected = group.optString("now").ifBlank { return null }
    val exit = group.optString("exit").ifBlank { return selected }
    return if (selected == exit) selected else "$selected（$exit）"
}

@Composable
internal fun TailnetLoginActions(raw: String, openEnrollment: () -> Unit) {
    val context = LocalContext.current
    val uri = remember(raw) {
        Uri.parse(raw).takeIf { it.scheme == "https" && !it.host.isNullOrBlank() && it.userInfo == null }
    }
    var feedback by remember(uri) { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (uri != null) {
            Button(onClick = {
                val intent = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
                feedback = if (runCatching { context.startActivity(intent) }.isSuccess) ""
                    else "系统无法打开登录链接。可以复制链接后在浏览器中打开。"
            }) { Text("打开浏览器完成组网登录") }
            TextButton(onClick = {
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                if (clipboard != null) {
                    val clip = ClipData.newPlainText("组网登录链接", uri.toString())
                    if (Build.VERSION.SDK_INT >= 33) {
                        clip.description.extras = PersistableBundle().apply {
                            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                        }
                    }
                    clipboard.setPrimaryClip(clip)
                    feedback = "已复制登录链接"
                }
            }) { Text("复制登录链接") }
        } else {
            Text("等待协调器提供网页登录链接。", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = openEnrollment) { Text("填写预授权密钥") }
        }
        if (feedback.isNotEmpty()) Text(feedback, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun TailnetOverview(
    running: Boolean, configured: Enrollment?, blocked: Boolean, openEnrollment: () -> Unit,
    adoptRoute: (String) -> Unit, adoptDns: (String) -> Unit,
) {
    val status by visibleSnapshot(running, JSONObject(), interval = 2000) { JSONObject(FusionVpn.tailnetStatus()) }
    val backend = status.optString("backendState")
    val scheme = MaterialTheme.colorScheme
    val name = configured?.hostname ?: "尚未配置"
    val self = status.optJSONObject("self")
    val routes = configured?.routes.orEmpty()
    val badge = when (backend) {
        "Running" -> "协调器已连接"
        "NeedsLogin" -> "等待登录"
        "NeedsMachineAuth" -> "等待批准"
        "Starting", "NoState" -> "正在连接"
        "Unavailable" -> "状态暂不可用"
        "Failed" -> "启动失败"
        else -> if (running) "路由已就绪" else "未连接"
    }
    val tint = when (backend) {
        "Running" -> Mesh
        "NeedsLogin", "NeedsMachineAuth" -> if (scheme.background.red < 0.3f) Color(0xFFF59E0B) else Color(0xFFB45309)
        "Failed" -> scheme.error
        else -> scheme.onSurfaceVariant
    }
    val shape = RoundedCornerShape(22.dp)
    Column(
        Modifier.fillMaxWidth().background(scheme.surface, shape).border(1.dp, scheme.outlineVariant, shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(configured?.controlUrl ?: "填写协调服务器与设备名",
                    color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            Capsule("接入设置", action = openEnrollment)
        }
        Text(
            badge, Modifier.background(tint.copy(alpha = 0.12f), CircleShape).padding(horizontal = 8.dp, vertical = 3.dp),
            color = tint, style = MaterialTheme.typography.labelMedium,
        )
        if (running && backend == "NeedsLogin") {
            TailnetLoginActions(status.optString("authUrl"), openEnrollment)
        }
        Hairline()
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                DeviceField("本机组网 IPv4", self?.optString("ipv4")?.ifBlank { null })
                self?.optString("ipv6")?.takeIf(String::isNotBlank)?.let { DeviceField("本机组网 IPv6", it) }
            }
            Column(Modifier.weight(1f)) { DeviceField("内网域名后缀", configured?.dnsSuffix?.ifBlank { null }) }
        }
        Hairline()
        Text("可访问的对端子网", color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        if (routes.isEmpty()) Text("未配置额外子网", style = MaterialTheme.typography.bodySmall)
        for (route in routes) Text(
            route, Modifier.background(Mesh.copy(alpha = 0.10f), CircleShape).padding(horizontal = 10.dp, vertical = 3.dp),
            color = Mesh, style = MaterialTheme.typography.labelMedium.merge(NumericText),
        )
    }

    val discoveredSuffix = status.optString("magicDnsSuffix")
    if (running && backend == "Running" && configured != null && configured.dnsSuffix.isBlank() &&
        discoveredSuffix.isNotBlank()
    ) {
        SettingsRow("协调器内网域名", discoveredSuffix, "启用域名解析", !blocked) { adoptDns(discoveredSuffix) }
    }
    if (configured != null) {
        SettingsRow("本机服务入站", configured.inbound.summary(), "编辑", !blocked, openEnrollment)
    }

    Text("组网设备", style = MaterialTheme.typography.titleSmall)
    val peers = status.rows("peers")
    if (peers.isEmpty()) {
        Text(
            if (backend == "Running") "当前没有可见的对端设备。" else "组网连接后显示对端设备。",
            style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
        )
        return
    }
    var search by rememberSaveable { mutableStateOf("") }
    OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), label = { Text("搜索组网设备") }, singleLine = true)
    val visible = peers.sortedByDescending { it.optBoolean("online") }
        .filter { it.optString("hostname").contains(search, true) || it.strings("ips").any { ip -> ip.contains(search) } }
    Column(Modifier.fillMaxWidth()) {
        Hairline()
        visible.forEach { peer ->
            val connected = peer.optBoolean("active")
            val online = peer.optBoolean("online")
            val relay = peer.optString("relay")
            val path = when {
                !online -> "离线"
                connected && peer.optString("directAddr").isNotBlank() -> "点对点直连"
                connected && relay.isNotBlank() -> "DERP $relay"
                else -> "在线"
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Box(Modifier.size(7.dp).background(if (online) Mesh else scheme.outlineVariant, CircleShape))
                Column(Modifier.weight(1f)) {
                    Text(peer.optString("hostname"), style = MaterialTheme.typography.titleSmall)
                    Text(peer.strings("ips").joinToString(" · "), style = MaterialTheme.typography.bodySmall.merge(NumericText),
                        color = scheme.onSurfaceVariant)
                }
                Text(path, style = MaterialTheme.typography.labelMedium, color = if (online) Mesh else scheme.onSurfaceVariant)
            }
            peer.strings("primaryRoutes").forEach { route ->
                val added = route in routes
                SettingsRow(route, "可转发子网", if (added) "已接入" else "接入此子网", !blocked && !added) { adoptRoute(route) }
            }
            Hairline()
        }
        if (visible.isEmpty()) Text("没有匹配的组网设备。", Modifier.padding(vertical = 10.dp), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun DeviceField(label: String, value: String?) {
    Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(value ?: "未分配", style = MaterialTheme.typography.titleSmall.merge(NumericText))
}

private enum class AppMode(val label: String) { All("全部"), Bypass("绕过所选"), Only("仅代理所选") }

private fun AppRouting.mode() = when (this) {
    AppRouting.All -> AppMode.All
    is AppRouting.BypassSelected -> AppMode.Bypass
    is AppRouting.OnlySelected -> AppMode.Only
}

private fun AppRouting.packages() = when (this) {
    AppRouting.All -> emptySet()
    is AppRouting.BypassSelected -> packages
    is AppRouting.OnlySelected -> packages
}

@Suppress("DEPRECATION")
private fun launchableApps(context: Context): List<Pair<String, String>> {
    val pm = context.packageManager
    return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
        .filterNot { it.first == context.packageName }.distinctBy { it.first }.sortedBy { it.second.lowercase() }
}

@Composable
internal fun VpnSettings(settings: HostSettings, blocked: Boolean, save: (AppRouting, Int) -> Unit) {
    var dialog by rememberSaveable { mutableStateOf(false) }
    SettingsRow("分应用走隧道", settings.appRouting.mode().label, "管理名单", !blocked) { dialog = true }
    Text("隧道 MTU", style = MaterialTheme.typography.titleSmall)
    Segmented(listOf(1280, 1400, 1500).map { it to it.toString() }, settings.mtu, !blocked) {
        save(settings.appRouting, it)
    }
    Hairline()
    if (!dialog) return
    val context = LocalContext.current
    val apps by visibleSnapshot(true, emptyList(), interval = 0L) { withContext(Dispatchers.IO) { launchableApps(context) } }
    var mode by remember { mutableStateOf(settings.appRouting.mode()) }
    var packages by remember { mutableStateOf(settings.appRouting.packages()) }
    var search by rememberSaveable { mutableStateOf("") }
    Drawer("分应用走隧道", { dialog = false }) {
        Segmented(AppMode.entries.map { it to it.label }, mode) { mode = it }
        if (mode != AppMode.All) {
            OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), label = { Text("应用名或包名") }, singleLine = true)
            Column {
                Hairline()
                apps.filter { (id, name) -> id.contains(search, true) || name.contains(search, true) }
                    .sortedByDescending { it.first in packages }.forEach { (id, name) ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(id in packages, { checked -> packages = if (checked) packages + id else packages - id })
                            Column {
                                Text(name, style = MaterialTheme.typography.titleSmall)
                                Text(id, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Hairline()
                    }
            }
        }
        val installed = packages.intersect(apps.map { it.first }.toSet())
        Capsule("保存分应用设置", mode != AppMode.Only || installed.isNotEmpty()) {
            val routing = when (mode) {
                AppMode.All -> AppRouting.All
                AppMode.Bypass -> AppRouting.BypassSelected(installed)
                AppMode.Only -> AppRouting.OnlySelected(installed)
            }
            save(routing, settings.mtu)
            dialog = false
        }
    }

}

@Composable
internal fun DiagnosticLogs(close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var source by rememberSaveable { mutableStateOf("") }
    var revision by remember { mutableStateOf(0) }
    var retained by remember { mutableStateOf(emptyList<JSONObject>()) }
    var cursor by remember { mutableStateOf(0L) }
    val snapshot by visibleSnapshot(true, emptyList(), revision = revision) {
        val next = JSONArray(FusionVpn.readLogs(cursor)).rows()
        if (next.isNotEmpty()) {
            cursor = next.last().optLong("seq")
            retained = (retained + next).takeLast(300)
        }
        retained
    }
    Drawer("网络诊断", close) {
        Segmented(listOf("" to "全部", "mihomo" to "代理", "tailscale" to "组网"), source) { source = it }
        Capsule("清空") {
            scope.launch {
                FusionVpn.clearLogs()
                retained = emptyList()
                revision++
            }
        }
        val rows = snapshot.filter { source.isEmpty() || it.optString("source") == source }
        if (rows.isEmpty()) Text("暂无日志。", style = MaterialTheme.typography.bodySmall)
        rows.asReversed().forEach {
            Text("${it.optString("level")} · ${it.optString("message")}", style = MaterialTheme.typography.bodySmall)
            Hairline()
        }
    }
}
