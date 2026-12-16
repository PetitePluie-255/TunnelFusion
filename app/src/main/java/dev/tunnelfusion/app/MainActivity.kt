package dev.tunnelfusion.app

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivity

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tunnelfusion.FusionVpn
import dev.tunnelfusion.TunnelMode
import dev.tunnelfusion.TunnelState

class HostApplication : Application() {
    internal val model by lazy { HostModel(this) }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val model = (application as HostApplication).model
        setContent { HostScreen(model) }
    }
}

@Suppress("DEPRECATION")
internal fun vpnNotification(context: Context): Notification {
    val builder = if (Build.VERSION.SDK_INT >= 26) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("vpn", "VPN 服务", NotificationManager.IMPORTANCE_LOW),
        )
        Notification.Builder(context, "vpn")
    } else {
        Notification.Builder(context)
    }
    val open = PendingIntent.getActivity(
        context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    return builder.setSmallIcon(R.drawable.ic_vpn_status)
        .setContentTitle("TunnelFusion")
        .setContentText("VPN 服务正在运行")
        .setContentIntent(open)
        .setOngoing(true)
        .build()
}

internal val Mesh: Color @Composable get() = if (MaterialTheme.colorScheme.isDark()) Color(0xFF2DD4BF) else Color(0xFF0D9488)
internal val Proxy: Color @Composable get() = if (MaterialTheme.colorScheme.isDark()) Color(0xFF4D82FF) else Color(0xFF1D5BFF)
private val Amber: Color @Composable get() = if (MaterialTheme.colorScheme.isDark()) Color(0xFFF59E0B) else Color(0xFFB45309)

private fun androidx.compose.material3.ColorScheme.isDark() = background.red < 0.3f

@Composable
private fun HostScreen(model: HostModel) {
    val settings by model.settings.collectAsStateWithLifecycle()
    val state by model.state.collectAsStateWithLifecycle()
    val page by model.page.collectAsStateWithLifecycle()
    val notice by model.notice.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    val errors by model.formErrors.collectAsStateWithLifecycle()
    val revision by model.proxyRevision.collectAsStateWithLifecycle()
    val mode = state.activeMode()
    var proxyTab by rememberSaveable { mutableStateOf(ProxyPage.Groups) }
    var showLogs by rememberSaveable { mutableStateOf(false) }
    var showEnrollment by rememberSaveable { mutableStateOf(false) }
    val openEnrollment = { showEnrollment = true }
    val traffic by visibleSnapshot(page == Page.Home && mode != null, org.json.JSONObject()) {
        org.json.JSONObject(dev.tunnelfusion.FusionVpn.trafficSummary())
    }
    val tailnet by visibleSnapshot(page == Page.Home && mode.hasTailnet(), org.json.JSONObject(), interval = 2000) {
        org.json.JSONObject(dev.tunnelfusion.FusionVpn.tailnetStatus())
    }
    val privateDnsActive by FusionVpn.privateDnsActive.collectAsStateWithLifecycle()
    val proxyExit by visibleSnapshot(
        page == Page.Home && mode.hasProxy(),
        "", interval = 2000, revision = revision,
    ) {
        val groups = org.json.JSONArray(FusionVpn.proxyGroups()).rows()
        val primary = groups.firstOrNull { it.optString("name") == "GLOBAL" } ?: groups.firstOrNull()
        when {
            primary == null -> ""
            !primary.optBoolean("selectable") && primary.optString("name") != "GLOBAL" -> {
                val resolved = primary.optString("exit").ifBlank { primary.optString("now") }
                if (resolved.isBlank()) primary.optString("name") else "${primary.optString("name")}（$resolved）"
            }
            else -> proxyExitLabel(primary).orEmpty()
        }
    }
    val authorization = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        model.onAuthorizationResult()
    }
    val dark = when (settings.theme) {
        "light" -> false
        "dark" -> true
        else -> isSystemInDarkTheme()
    }
    val scheme = if (dark) {
        darkColorScheme(
            primary = Color(0xFF4D82FF), onPrimary = Color(0xFF082351),
            background = Color(0xFF12151B), surface = Color(0xFF1A1F28),
            surfaceVariant = Color(0xFF232936), outlineVariant = Color(0xFF2A3140),
            onBackground = Color(0xFFEDF0F6), onSurface = Color(0xFFEDF0F6),
            onSurfaceVariant = Color(0xFF8C95A6), error = Color(0xFFF87171),
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF1D5BFF), onPrimary = Color.White,
            background = Color(0xFFF5F6F8), surface = Color.White,
            surfaceVariant = Color(0xFFEBEEF3), outlineVariant = Color(0xFFDFE3EC),
            onBackground = Color(0xFF14181F), onSurface = Color(0xFF14181F),
            onSurfaceVariant = Color(0xFF636B78), error = Color(0xFFDC2626),
        )
    }
    val blocked = busy || state is TunnelState.Starting || state == TunnelState.Stopping
    val activity = LocalActivity.current as? ComponentActivity
    LaunchedEffect(activity, dark) {
        activity?.enableEdgeToEdge(
            statusBarStyle = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
    }
    MaterialTheme(colorScheme = scheme, typography = PrototypeType) {
        Scaffold(
            containerColor = scheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                Box(
                    Modifier.fillMaxWidth().background(scheme.background)
                        .padding(top = WindowInsets.safeDrawing.asPaddingValues().calculateTopPadding()),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val title = when (page) {
                            Page.Home -> "隧道总览"
                            Page.Proxy -> "公网代理"
                            Page.Tailnet -> "私有组网"
                            Page.Settings -> "应用设置"
                        }
                        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium)
                        VpnIndicator(state)
                        Capsule("诊断") { showLogs = true }
                    }
                }
            },
            bottomBar = {
                Column(Modifier.background(scheme.surface)) {
                    Hairline()
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Row(
                            Modifier.widthIn(max = 680.dp).fillMaxWidth().navigationBarsPadding()
                                .padding(horizontal = 8.dp, vertical = 6.dp).selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Page.entries.forEach { item ->
                                val selected = item == page
                                val tint = if (selected) Proxy else scheme.onSurfaceVariant
                                Column(
                                    Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                                        .background(if (selected) Proxy.copy(alpha = 0.09f) else Color.Transparent)
                                        .selectable(selected, role = Role.Tab, onClick = { model.selectPage(item) })
                                        .heightIn(min = 48.dp).padding(vertical = 5.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
                                ) {
                                    PageIcon(item, tint)
                                    Text(item.title, color = tint, style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                }
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding).imePadding(), contentAlignment = Alignment.TopCenter) {
                val scroll = androidx.compose.runtime.key(page) { rememberScrollState() }
                Column(
                    Modifier.widthIn(max = 680.dp).fillMaxWidth().verticalScroll(scroll)
                        .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    StatusNotice(state, notice)
                    when (page) {
                        Page.Home -> Dashboard(
                            settings, state, blocked,
                            toggleMesh = {
                                if (it && settings.enrollment == null) openEnrollment()
                                else model.toggle(tailnet = it, authorize = authorization::launch)
                            },
                            toggleProxy = {
                                if (it && settings.selected == null) proxyTab = ProxyPage.Profiles
                                model.toggle(proxy = it, authorize = authorization::launch)
                            },
                            stop = model::stop,
                            openProfiles = {
                                proxyTab = ProxyPage.Profiles
                                model.selectPage(Page.Proxy)
                            },
                            openEnrollment = openEnrollment,
                            proxyExit = proxyExit,
                            privateDnsActive = privateDnsActive,
                            traffic = traffic,
                            tailnet = tailnet,
                            connections = {
                                proxyTab = ProxyPage.Connections
                                model.selectPage(Page.Proxy)
                            },
                        )
                        Page.Proxy -> ProxyTools(
                            proxyTab, { proxyTab = it }, settings, mode != null, mode.hasProxy(),
                            blocked, notice, revision, model, authorization::launch,
                        )
                        Page.Tailnet -> TailnetOverview(
                            mode.hasTailnet(), settings.enrollment, blocked, openEnrollment,
                            adoptRoute = { model.adoptRoute(it, authorization::launch) },
                            adoptDns = { model.adoptDnsSuffix(it, authorization::launch) },
                        )
                        Page.Settings -> {
                            SettingsPage(settings.theme, blocked, model::selectTheme)
                            VpnSettings(settings, blocked) { routing, mtu ->
                                model.updateVpnSettings(routing, mtu, authorization::launch)
                            }
                        }
                    }
                }
            }
        }
        if (showEnrollment) {
            Drawer("私有组网接入设置", { showEnrollment = false }, expandOnOpen = true) {
                if (notice != null) Text(notice.orEmpty(), style = MaterialTheme.typography.bodySmall)
                EnrollmentPage(settings.enrollment, blocked, errors, model) { config, key ->
                    model.saveEnrollment(config, key, authorization::launch)
                }
            }
        }
        if (showLogs) DiagnosticLogs { showLogs = false }
    }
}

@Composable
private fun StatusNotice(state: TunnelState, notice: String?) {
    when (state) {
        TunnelState.Revoked -> Notice(
            "系统已撤销 VPN 权限", "重新开启任一通路即可申请授权。", MaterialTheme.colorScheme.error,
        )
        is TunnelState.Failed -> Notice("VPN 启动失败", runtimeReason(state.message), MaterialTheme.colorScheme.error)
        is TunnelState.UpdateFailed -> Notice("更新失败，原配置仍在运行", runtimeReason(state.message), Amber)
        else -> Unit
    }
    if (notice != null) Notice(notice, null, MaterialTheme.colorScheme.primary)
}

private fun runtimeReason(message: String) = when {
    message.startsWith("could not download ") && message.endsWith(" data over the underlying network") ->
        "无法通过当前网络下载 ${message.split(' ')[3]} 数据。"
    message.endsWith("a rule references an undefined target") -> "有规则引用了当前配置中不存在的出站、子规则或规则集。"
    message.endsWith("invalid routing rule") -> "有一条路由规则的格式无效。"
    message.endsWith("invalid proxy definition") -> "代理节点、策略组或节点提供者的配置无效。"
    message.endsWith("invalid DNS configuration") -> "DNS 配置无效。"
    message.contains("rejected the routing", ignoreCase = true) -> "核心拒绝了当前路由配置，请检查 YAML 中的节点和规则。"
    message.contains("invalid mihomo", ignoreCase = true) -> "Mihomo YAML 格式无效。"
    message.contains("rejected the VPN", ignoreCase = true) -> "Android 未能建立 VPN，请检查系统授权。"
    message.isBlank() -> "没有收到具体错误，请重新开启。"
    else -> message
}

@Composable
private fun Notice(title: String, detail: String?, tint: Color) {
    Column(
        Modifier.fillMaxWidth().background(tint.copy(alpha = 0.10f), RoundedCornerShape(16.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(title, color = tint, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun VpnIndicator(state: TunnelState) {
    val active = state.activeMode()
    val busy = state is TunnelState.Starting || state == TunnelState.Stopping
    val tint = when {
        state == TunnelState.Revoked -> MaterialTheme.colorScheme.error
        active.hasTailnet() -> Mesh
        active.hasProxy() -> Proxy
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val label = when (state) {
        is TunnelState.Starting -> "正在启动"
        TunnelState.Stopping -> "正在断开"
        else -> when (active) {
            TunnelMode.PROXY_AND_TAILNET -> "双路合流中"
            TunnelMode.PROXY -> "仅公网代理"
            TunnelMode.TAILNET -> "仅私有组网"
            null -> "VPN 已关闭"
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (busy) CircularProgressIndicator(Modifier.size(10.dp), color = tint, strokeWidth = 1.5.dp)
        else Box(Modifier.size(7.dp).background(tint, CircleShape))
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun Dashboard(
    settings: HostSettings,
    state: TunnelState,
    blocked: Boolean,
    toggleMesh: (Boolean) -> Unit,
    toggleProxy: (Boolean) -> Unit,
    stop: () -> Unit,
    openProfiles: () -> Unit,
    openEnrollment: () -> Unit,
    proxyExit: String,
    privateDnsActive: Boolean,
    traffic: org.json.JSONObject,
    tailnet: org.json.JSONObject,
    connections: () -> Unit,
) {
    val active = state.activeMode()
    val requested = (state as? TunnelState.Starting)?.mode
    val shown = requested ?: active
    val self = tailnet.optJSONObject("self")
    val backend = tailnet.optString("backendState")
    val needsLogin = active.hasTailnet() && backend == "NeedsLogin"
    val scheme = MaterialTheme.colorScheme
    val selected = settings.selected
    val enrollment = settings.enrollment
    if (active.hasTailnet() && !enrollment?.dnsSuffix.isNullOrBlank() && privateDnsActive) {
        Notice(
            "系统“私人 DNS”已开启",
            "加密私人 DNS 可能绕过内网域名解析。如果无法访问内网域名，请将私人 DNS 设为自动或关闭。",
            Amber,
        )
    }
    if (needsLogin) {
        Column(Modifier.fillMaxWidth().background(Amber.copy(alpha = 0.10f), RoundedCornerShape(16.dp)).padding(12.dp)) {
            Text("组网等待登录", color = Amber, style = MaterialTheme.typography.titleSmall)
            TailnetLoginActions(tailnet.optString("authUrl"), openEnrollment)
        }
    }
    Surface(
        shape = RoundedCornerShape(24.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, scheme.outlineVariant),
        color = scheme.surface,
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Channel(
                    "私有组网", enrollment?.hostname ?: "待接入",
                    when {
                        needsLogin -> "等待登录"
                        active.hasTailnet() && backend == "Running" ->
                            self?.optString("ipv4")?.ifBlank { null } ?: "协调器已连接"
                        active.hasTailnet() && backend == "NeedsMachineAuth" -> "等待协调器批准"
                        active.hasTailnet() && backend == "Failed" -> "组网节点启动失败"
                        active.hasTailnet() -> "组网路由已就绪"
                        requested.hasTailnet() -> "正在准备路由"
                        else -> "已停用"
                    }, shown.hasTailnet(), !blocked, Mesh, toggleMesh, Modifier.weight(1f),
                    if (needsLogin) Amber else scheme.onSurfaceVariant,
                )
                Channel(
                    "公网代理", proxyExit.takeIf { active.hasProxy() && it.isNotBlank() } ?: selected?.name ?: "待导入",
                    when {
                        active.hasProxy() -> when (settings.routingMode) {
                            dev.tunnelfusion.ProxyRoutingMode.GLOBAL -> "全局代理"
                            dev.tunnelfusion.ProxyRoutingMode.DIRECT -> "全局直连"
                            dev.tunnelfusion.ProxyRoutingMode.RULE -> "按规则分流"
                            else -> "跟随订阅规则"
                        }
                        requested.hasProxy() -> "正在准备路由"
                        else -> "已停用"
                    }, shown.hasProxy(), !blocked, Proxy, toggleProxy, Modifier.weight(1f), scheme.onSurfaceVariant,
                )
            }
            Box(Modifier.padding(vertical = 12.dp)) { RouteDiagram(active) }
            Hairline()
            Row(Modifier.fillMaxWidth().padding(top = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Rate("下行", if (active != null) traffic.optLong("downBps") else 0, Modifier.weight(1f))
                    Rate("上行", if (active != null) traffic.optLong("upBps") else 0, Modifier.weight(1f))
                }
                if (active != null || requested != null) Capsule("关闭 VPN", action = stop)
            }
            if (active == null && requested == null && !blocked) {
                Text("点击任一通路启动", color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    Text(
        when (active) {
            TunnelMode.PROXY_AND_TAILNET -> "内网地址与域名优先走组网，其余流量按代理配置转发。"
            TunnelMode.TAILNET -> "仅接管组网网段与域名，公网流量走系统网络。"
            TunnelMode.PROXY -> "公网流量按当前订阅与所选节点转发。"
            null -> if (blocked) "正在应用 VPN 路由。" else "系统 VPN 未启用。"
        },
        modifier = Modifier.padding(horizontal = 4.dp),
        color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
    )
    Column(Modifier.fillMaxWidth().padding(top = 5.dp)) {
        Hairline()
        val quota = selected?.quota?.takeIf { it.total > 0 }
        SummaryRow("当前代理订阅", selected?.name ?: "尚未导入 YAML", "更换订阅", Proxy,
            quota?.let { "${formatBytes(it.upload + it.download)} / ${formatBytes(it.total)}" }, openProfiles)
        val domain = self?.optString("dnsName")?.trimEnd('.')?.ifBlank { null }
        SummaryRow("本机内网域名与子网", domain ?: if (enrollment == null) "尚未配置组网" else "尚未取得内网域名",
            "接入设置", Mesh, enrollment?.routes?.let { "${it.size} 个对端子网" }, openEnrollment)
        if (enrollment != null) {
            SummaryRow("本机服务入站", enrollment.inbound.summary(), "接入设置", Mesh, null, openEnrollment)
        }
        val count = if (active == null) 0 else traffic.optInt("connectionCount")
        SummaryRow("实时活跃连接", if (count == 0) "当前无活跃连接" else "$count 条连接",
            "查看连接", scheme.onSurfaceVariant, null, connections)
    }
}

@Composable
private fun Rate(label: String, value: Long, modifier: Modifier) {
    Text(
        "$label ${formatBytes(value)}/s",
        modifier = modifier, maxLines = 1, overflow = TextOverflow.Ellipsis,
        style = MaterialTheme.typography.labelMedium.merge(NumericText),
    )
}

@Composable
private fun SummaryRow(label: String, value: String, action: String, tint: Color, note: String?, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Column(horizontalAlignment = Alignment.End) {
            if (note != null) Text(note, color = tint, style = MaterialTheme.typography.labelMedium.merge(NumericText))
            Capsule(action, action = onClick)
        }
    }
    Hairline()
}

@Composable
private fun Channel(
    title: String, name: String, detail: String, on: Boolean, enabled: Boolean,
    tint: Color, toggle: (Boolean) -> Unit, modifier: Modifier, detailTint: Color,
) {
    val shape = RoundedCornerShape(16.dp)
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier.clip(shape).background(if (on) tint.copy(alpha = 0.10f) else scheme.background)
            .border(1.dp, if (on) tint else Color.Transparent, shape)
            .toggleable(value = on, enabled = enabled, role = Role.Switch, onValueChange = toggle)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, color = if (on) tint else scheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f))
            Box(Modifier.size(32.dp, 16.dp)
                .background(if (on) tint else scheme.outlineVariant, CircleShape).padding(2.dp),
                contentAlignment = if (on) Alignment.CenterEnd else Alignment.CenterStart) {
                Box(Modifier.size(12.dp).background(Color.White, CircleShape))
            }
        }
        Text(name, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(detail, style = MaterialTheme.typography.bodySmall.merge(NumericText), color = detailTint, maxLines = 1)
    }
}

@Composable
private fun RouteDiagram(mode: TunnelMode?) {
    val scheme = MaterialTheme.colorScheme
    val mesh = if (mode.hasTailnet()) Mesh else scheme.outlineVariant
    val proxy = if (mode.hasProxy()) Proxy else if (mode.hasTailnet()) scheme.onSurfaceVariant else scheme.outlineVariant
    val trunk = when (mode) {
        TunnelMode.PROXY_AND_TAILNET -> scheme.onSurface
        TunnelMode.PROXY -> proxy
        TunnelMode.TAILNET -> mesh
        null -> scheme.outlineVariant
    }
    Box(Modifier.fillMaxWidth().height(64.dp)) {
        Canvas(Modifier.matchParentSize()) {
            fun position(x: Float, y: Float) = Offset(x * size.width / 320, y * size.height / 68)
            fun branch(from: Float, to: Float) = Path().apply {
                val start = position(from, 4f)
                val control1 = position(from, 32f)
                val control2 = position(to, 22f)
                val end = position(to, 44f)
                moveTo(start.x, start.y)
                cubicTo(control1.x, control1.y, control2.x, control2.y, end.x, end.y)
                lineTo(position(160f, 44f).x, end.y)
            }
            drawPath(branch(76f, 154f), mesh,
                style = Stroke(if (mode.hasTailnet()) 2.75.dp.toPx() else 1.5.dp.toPx(), cap = StrokeCap.Round))
            drawPath(branch(244f, 166f), proxy, style = Stroke(
                if (mode.hasProxy()) 2.75.dp.toPx() else 1.5.dp.toPx(), cap = StrokeCap.Round,
                pathEffect = if (mode == TunnelMode.TAILNET) PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx())) else null,
            ))
            drawLine(trunk, position(160f, 44f), position(160f, 64f),
                if (mode == null) 1.5.dp.toPx() else 3.5.dp.toPx(), StrokeCap.Round)
            drawCircle(trunk, 4.5.dp.toPx(), position(160f, 44f))
        }
        if (mode.hasTailnet()) Text("优先匹配内网", Modifier.align(Alignment.TopStart).padding(start = 4.dp, top = 28.dp),
            color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        if (mode != null) Text(
            if (mode.hasProxy()) "订阅转发" else "公网旁路直连",
            Modifier.align(Alignment.TopEnd).padding(end = 4.dp, top = 28.dp),
            color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
internal fun SettingsRow(title: String, detail: String, action: String, enabled: Boolean = true, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Capsule(action, enabled, action = onClick)
        }
        Hairline()
    }
}

@Composable
private fun PageIcon(page: Page, tint: Color) {
    Canvas(Modifier.size(19.dp)) {
        val stroke = 1.55.dp.toPx()
        fun point(x: Float, y: Float) = Offset(x * size.width / 24, y * size.height / 24)
        fun line(x: Float, y: Float, x2: Float, y2: Float) =
            drawLine(tint, point(x, y), point(x2, y2), stroke, StrokeCap.Round)
        fun ring(x: Float, y: Float, r: Float) =
            drawCircle(tint, r * size.width / 24, point(x, y), style = Stroke(stroke))
        when (page) {
            Page.Home -> {
                line(4f, 6f, 9f, 6f)
                line(9f, 6f, 12f, 11f)
                line(12f, 11f, 15f, 6f)
                line(15f, 6f, 20f, 6f)
                line(12f, 11f, 12f, 18f)
                ring(12f, 20f, 1.5f)
            }
            Page.Proxy -> {
                ring(12f, 12f, 9f)
                line(4f, 9f, 20f, 9f)
                line(4f, 15f, 20f, 15f)
                drawOval(tint, point(8f, 3f), androidx.compose.ui.geometry.Size(size.width / 3, size.height * .75f),
                    style = Stroke(stroke))
            }
            Page.Tailnet -> {
                ring(6f, 7f, 2.5f)
                ring(18f, 7f, 2.5f)
                ring(12f, 18f, 2.5f)
                line(9f, 7f, 15f, 7f)
                line(7.5f, 9.3f, 10.8f, 15.7f)
                line(16.5f, 9.3f, 13.2f, 15.7f)
            }
            Page.Settings -> {
                ring(12f, 12f, 8.5f)
                ring(12f, 12f, 3f)
                line(12f, 1f, 12f, 3.5f)
                line(12f, 20.5f, 12f, 23f)
                line(1f, 12f, 3.5f, 12f)
                line(20.5f, 12f, 23f, 12f)
            }
        }
    }
}

@Composable
private fun SettingsPage(theme: String, blocked: Boolean, select: (String) -> Unit) {
    val context = LocalContext.current
    val permission = "android.permission.ACCESS_LOCAL_NETWORK"
    var granted by remember { mutableStateOf(context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    Hairline()
    Text("外观", style = MaterialTheme.typography.titleSmall)
    Segmented(listOf("system" to "跟随系统", "light" to "浅色", "dark" to "深色"), theme, !blocked, select)
    Hairline()
    if (Build.VERSION.SDK_INT >= 37) {
        SettingsRow(
            "局域网访问权限", if (granted) "已授权" else "访问局域网内的协调服务器时需要此权限",
            if (granted) "已授权" else "授权", !granted,
        ) { launcher.launch(permission) }
    }
}
