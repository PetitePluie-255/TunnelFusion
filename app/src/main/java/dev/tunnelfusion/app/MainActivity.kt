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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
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
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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

internal val Mesh: Color @Composable get() = if (MaterialTheme.colorScheme.isDark()) Color(0xFF43D8C6) else Color(0xFF087C73)
internal val Proxy: Color @Composable get() = if (MaterialTheme.colorScheme.isDark()) Color(0xFF83AAFF) else Color(0xFF1D5BEB)
private val Amber: Color @Composable get() = if (MaterialTheme.colorScheme.isDark()) Color(0xFFFFC276) else Color(0xFF944308)

private fun androidx.compose.material3.ColorScheme.isDark() = background.red < 0.3f

@Composable
private fun HostScreen(model: HostModel) {
    val settings by model.settings.collectAsStateWithLifecycle()
    val state by model.state.collectAsStateWithLifecycle()
    val page by model.page.collectAsStateWithLifecycle()
    val notice by model.notice.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    val errors by model.formErrors.collectAsStateWithLifecycle()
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
            primary = Color(0xFF83AAFF), onPrimary = Color(0xFF082351),
            background = Color(0xFF12151B), surface = Color(0xFF1A1F28),
            surfaceVariant = Color(0xFF262E3A), outlineVariant = Color(0xFF384352),
            onBackground = Color(0xFFEDF0F6), onSurface = Color(0xFFEDF0F6),
            onSurfaceVariant = Color(0xFFA5AFBF), error = Color(0xFFFFABAB),
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF1D5BEB), onPrimary = Color.White,
            background = Color(0xFFF5F6F8), surface = Color.White,
            surfaceVariant = Color(0xFFEBEEF3), outlineVariant = Color(0xFFDFE3EC),
            onBackground = Color(0xFF14181F), onSurface = Color(0xFF14181F),
            onSurfaceVariant = Color(0xFF565F6D), error = Color(0xFFB72328),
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
    MaterialTheme(colorScheme = scheme) {
        Scaffold(
            containerColor = scheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                Row(
                    Modifier.fillMaxWidth()
                        .padding(top = WindowInsets.safeDrawing.asPaddingValues().calculateTopPadding())
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(36.dp).background(Color(0xFF17222D), RoundedCornerShape(12.dp)),
                        contentAlignment = Alignment.Center) {
                        ConduitIcon(Modifier.size(22.dp), Color(0xFF43D8C6), Color(0xFF83AAFF))
                    }
                    Spacer(Modifier.width(10.dp))
                    Text("TunnelFusion", fontSize = 21.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                }
            },
            bottomBar = {
                NavigationBar(containerColor = scheme.surface, tonalElevation = 0.dp) {
                    Page.entries.forEach { item ->
                        NavigationBarItem(
                            selected = item == page,
                            onClick = { model.selectPage(item) },
                            icon = { PageIcon(item, if (item == page) Proxy else scheme.onSurfaceVariant) },
                            label = { Text(item.title) },
                            colors = NavigationBarItemDefaults.colors(
                                indicatorColor = Proxy.copy(alpha = 0.12f),
                                selectedTextColor = Proxy,
                            ),
                        )
                    }
                }
            },
        ) { padding ->
            Column(
                Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                StatusNotice(state, notice)
                if (page != Page.Home) {
                    when (state) {
                        is TunnelState.Starting -> Text("正在启动 VPN", style = MaterialTheme.typography.labelLarge)
                        TunnelState.Stopping -> Text("正在断开 VPN", style = MaterialTheme.typography.labelLarge)
                        else -> Unit
                    }
                }
                when (page) {
                    Page.Home -> Dashboard(
                        settings, state, blocked,
                        toggleMesh = { model.toggle(tailnet = it, authorize = authorization::launch) },
                        toggleProxy = { model.toggle(proxy = it, authorize = authorization::launch) },
                        stop = model::stop,
                        open = model::selectPage,
                    )
                    Page.Proxy -> ProfilePage(settings, blocked, notice, model) {
                        model.selectProfile(it, authorization::launch)
                    }
                    Page.Tailnet -> EnrollmentPage(settings.enrollment, blocked, errors, model) { config, key ->
                        model.saveEnrollment(config, key, authorization::launch)
                    }
                    Page.Settings -> SettingsPage(settings.theme, blocked, model::selectTheme)
                }
                Spacer(Modifier.height(8.dp))
            }
        }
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
private fun Dashboard(
    settings: HostSettings,
    state: TunnelState,
    blocked: Boolean,
    toggleMesh: (Boolean) -> Unit,
    toggleProxy: (Boolean) -> Unit,
    stop: () -> Unit,
    open: (Page) -> Unit,
) {
    val active = state.activeMode()
    val requested = (state as? TunnelState.Starting)?.mode
    val shown = requested ?: active
    val progress = requested != null || state == TunnelState.Stopping
    val badge = when (state) {
        is TunnelState.Starting -> "正在启动 VPN"
        TunnelState.Stopping -> "正在断开 VPN"
        else -> if (active != null) "VPN 已启动" else "VPN 已关闭"
    }
    val modeTitle = when (active) {
        TunnelMode.PROXY_AND_TAILNET -> "融合运行"
        TunnelMode.PROXY -> "仅公网代理"
        TunnelMode.TAILNET -> "仅私有组网"
        null -> if (progress) "正在应用通路" else "两条通路均已关闭"
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("总览", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        if (progress) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
        Text(badge, color = if (active != null) Mesh else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium)
    }
    Surface(
        shape = RoundedCornerShape(24.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Channel(
                    "私有组网", settings.enrollment?.hostname ?: "待接入",
                    when {
                        active.hasTailnet() -> "组网路由已就绪"
                        requested.hasTailnet() -> "正在准备路由"
                        else -> "已停用"
                    }, shown.hasTailnet(), !blocked, Mesh, toggleMesh, Modifier.weight(1f),
                )
                Channel(
                    "公网代理", settings.selected?.name ?: "待导入",
                    when {
                        active.hasProxy() -> "代理路由已就绪"
                        requested.hasProxy() -> "正在准备路由"
                        else -> "已停用"
                    }, shown.hasProxy(), !blocked, Proxy, toggleProxy, Modifier.weight(1f),
                )
            }
            RouteDiagram(active)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(Modifier.fillMaxWidth().padding(top = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(modeTitle, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                TextButton(onClick = stop, enabled = active != null || requested != null) { Text("全部断开") }
            }
        }
    }
    Text(
        when (active) {
            TunnelMode.PROXY_AND_TAILNET -> "组网网段与域名优先匹配，其余流量按代理配置分流。"
            TunnelMode.TAILNET -> "组网网段与 DNS 由 VPN 接管，公网流量走系统网络。"
            TunnelMode.PROXY -> "公网流量进入 VPN，按当前 YAML 配置分流。"
            null -> if (progress) "Android 正在切换 VPN 路由。" else "打开任一通路即可启动。"
        },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    SettingsRow("代理配置", settings.selected?.name ?: "尚未导入 YAML", "管理") { open(Page.Proxy) }
    SettingsRow("组网接入", settings.enrollment?.controlUrl ?: "尚未配置协调服务器", "设置") { open(Page.Tailnet) }
}

@Composable
private fun Channel(
    title: String, name: String, detail: String, on: Boolean, enabled: Boolean,
    tint: Color, toggle: (Boolean) -> Unit, modifier: Modifier,
) {
    val shape = RoundedCornerShape(17.dp)
    Column(
        modifier.background(if (on) tint.copy(alpha = 0.10f) else MaterialTheme.colorScheme.background, shape)
            .border(1.dp, if (on) tint.copy(alpha = 0.50f) else MaterialTheme.colorScheme.outlineVariant, shape)
            .toggleable(value = on, enabled = enabled, role = Role.Switch, onValueChange = toggle)
            .padding(11.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, color = tint, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
            Switch(
                checked = on, onCheckedChange = null, enabled = enabled,
                colors = SwitchDefaults.colors(checkedTrackColor = tint, disabledCheckedTrackColor = tint.copy(alpha = 0.48f)),
                modifier = Modifier.padding(start = 2.dp),
            )
        }
        Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun RouteDiagram(mode: TunnelMode?) {
    val missing = MaterialTheme.colorScheme.outlineVariant
    val mesh = if (mode.hasTailnet()) Mesh else missing
    val proxy = if (mode.hasProxy()) Proxy else missing
    val trunk = when (mode) {
        TunnelMode.PROXY_AND_TAILNET -> MaterialTheme.colorScheme.onSurface
        TunnelMode.PROXY -> proxy
        TunnelMode.TAILNET -> mesh
        null -> missing
    }
    Canvas(Modifier.fillMaxWidth().height(76.dp)) {
        val x = size.width / 2
        val y = size.height * 0.59f
        val left = Path().apply {
            moveTo(size.width * 0.24f, 0f)
            cubicTo(size.width * 0.24f, y, x, y * 0.40f, x, y)
        }
        val right = Path().apply {
            moveTo(size.width * 0.76f, 0f)
            cubicTo(size.width * 0.76f, y, x, y * 0.40f, x, y)
        }
        drawPath(left, mesh, style = Stroke(if (mode.hasTailnet()) 3.dp.toPx() else 1.5.dp.toPx(), cap = StrokeCap.Round))
        drawPath(right, proxy, style = Stroke(
            if (mode.hasProxy()) 3.dp.toPx() else 1.5.dp.toPx(), cap = StrokeCap.Round,
            pathEffect = if (mode == TunnelMode.TAILNET) PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx())) else null,
        ))
        drawLine(trunk, Offset(x, y), Offset(x, size.height - 8.dp.toPx()), 3.dp.toPx(), cap = StrokeCap.Round)
        drawCircle(trunk, 4.dp.toPx(), Offset(x, y))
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
            TextButton(onClick = onClick, enabled = enabled) { Text(action) }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun ConduitIcon(modifier: Modifier, mesh: Color, proxy: Color) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        fun branch(from: Float) = Path().apply {
            moveTo(from, h * 0.12f)
            cubicTo(from, h * 0.45f, w / 2, h * 0.42f, w / 2, h * 0.66f)
        }
        drawPath(branch(w * 0.18f), mesh, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
        drawPath(branch(w * 0.82f), proxy, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
        drawLine(Color.White, Offset(w / 2, h * 0.66f), Offset(w / 2, h * 0.90f), 2.dp.toPx(), StrokeCap.Round)
    }
}

@Composable
private fun PageIcon(page: Page, tint: Color) {
    if (page == Page.Tailnet) {
        ConduitIcon(Modifier.size(21.dp), tint, tint)
        return
    }
    Canvas(Modifier.size(21.dp)) {
        val w = size.width
        val h = size.height
        val stroke = 1.65.dp.toPx()
        fun line(x: Float, y: Float, x2: Float, y2: Float) =
            drawLine(tint, Offset(w * x, h * y), Offset(w * x2, h * y2), stroke, StrokeCap.Round)
        when (page) {
            Page.Home -> {
                drawRoundRect(tint, Offset(w * .12f, h * .13f), Size(w * .76f, h * .74f),
                    androidx.compose.ui.geometry.CornerRadius(w * .15f), style = Stroke(stroke))
                line(.31f, .63f, .31f, .47f)
                line(.50f, .63f, .50f, .33f)
                line(.69f, .63f, .69f, .41f)
            }
            Page.Proxy -> {
                line(.14f, .31f, .86f, .31f)
                line(.14f, .68f, .86f, .68f)
                drawCircle(tint, w * .11f, Offset(w * .35f, h * .31f))
                drawCircle(tint, w * .11f, Offset(w * .65f, h * .68f))
            }
            Page.Settings -> {
                drawCircle(tint, w * .36f, style = Stroke(stroke))
                drawCircle(tint, w * .13f, style = Stroke(stroke))
                line(.5f, .06f, .5f, .17f)
                line(.5f, .83f, .5f, .94f)
                line(.06f, .5f, .17f, .5f)
                line(.83f, .5f, .94f, .5f)
            }
            Page.Tailnet -> Unit
        }
    }
}

@Composable
private fun SettingsPage(theme: String, blocked: Boolean, select: (String) -> Unit) {
    val context = LocalContext.current
    val permission = "android.permission.ACCESS_LOCAL_NETWORK"
    var granted by remember { mutableStateOf(context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    Text("设置", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
    Text("外观", style = MaterialTheme.typography.titleMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("system" to "跟随系统", "light" to "浅色", "dark" to "深色").forEach { (key, label) ->
            androidx.compose.material3.FilterChip(selected = theme == key, onClick = { select(key) }, label = { Text(label) }, enabled = !blocked)
        }
    }
    if (Build.VERSION.SDK_INT >= 37) {
        SettingsRow(
            "局域网访问", if (granted) "已授权" else "访问局域网内的协调服务器时需要此权限",
            "授权", !granted,
        ) { launcher.launch(permission) }
    }
}
