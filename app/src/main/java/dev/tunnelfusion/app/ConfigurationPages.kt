package dev.tunnelfusion.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

private enum class ImportKind(val label: String) { File("本地文件"), Paste("粘贴 YAML"), Url("订阅链接") }

@Composable
internal fun ProfilePage(
    settings: HostSettings, running: Boolean, blocked: Boolean, notice: String?, model: HostModel,
    authorize: (android.content.Intent) -> Unit,
) {
    var delete by remember { mutableStateOf<Profile?>(null) }
    var importKind by rememberSaveable { mutableStateOf<ImportKind?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            importKind = null
            model.importFile(uri)
        }
    }
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("各订阅独立记忆所选节点", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant)
        Capsule("导入配置", !blocked, Proxy) {
            model.notice.value = null
            importKind = ImportKind.File
        }
    }
    if (settings.profiles.isEmpty()) {
        Text("导入 Mihomo YAML 后即可启用代理。", color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
    Column(Modifier.fillMaxWidth()) {
        Hairline()
        settings.profiles.forEach { profile ->
            val selected = profile.id == settings.selectedId
            val kind = if (profile.sourceUrl != null) "远程订阅" else "本地 YAML"
            Column(
                Modifier.background(if (selected) Proxy.copy(alpha = 0.09f) else Color.Transparent)
                    .padding(horizontal = 8.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Row(
                        Modifier.weight(1f).selectable(selected, enabled = !blocked && !selected, role = Role.RadioButton,
                            onClick = { model.selectProfile(profile.id, authorize) }).padding(vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(7.dp).background(if (selected) Proxy else scheme.outlineVariant, CircleShape))
                        Text(profile.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (profile.sourceUrl != null) Capsule("更新", !blocked, Proxy) { model.refreshProfile(profile, authorize) }
                    Capsule("删除", !blocked && !(selected && running)) { delete = profile }
                }
                val amount = profile.quota
                Column(Modifier.fillMaxWidth().padding(start = 15.dp, bottom = 4.dp)) {
                    if (amount != null && amount.total > 0) {
                        val used = amount.upload.toDouble() + amount.download.toDouble()
                        androidx.compose.material3.LinearProgressIndicator(
                            progress = { (used / amount.total).coerceIn(0.0, 1.0).toFloat() },
                            modifier = Modifier.fillMaxWidth().height(5.dp), color = Proxy, trackColor = scheme.surfaceVariant,
                        )
                        Text("已用 ${formatBytes(used.toLong())} / ${formatBytes(amount.total)}",
                            style = MaterialTheme.typography.bodySmall.merge(NumericText), color = scheme.onSurfaceVariant)
                    } else {
                        Text(if (selected) "当前配置 · $kind" else kind, style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant)
                    }
                    amount?.expires?.let { expires ->
                        val date = java.text.DateFormat.getDateInstance()
                            .format(java.util.Date(expires.coerceAtMost(Long.MAX_VALUE / 1000) * 1000))
                        Text("$date 到期", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    }
                }
            }
            Hairline()
        }
    }
    delete?.let { profile ->
        AlertDialog(
            onDismissRequest = { delete = null },
            title = { Text("删除「${profile.name}」？") },
            confirmButton = { TextButton(onClick = { model.deleteProfile(profile.id); delete = null }) { Text("删除") } },
            dismissButton = { TextButton(onClick = { delete = null }) { Text("取消") } },
        )
    }
    val currentImport = importKind
    if (currentImport != null) {
        var name by rememberSaveable { mutableStateOf("") }
        var yaml by remember { mutableStateOf("") }
        var url by rememberSaveable { mutableStateOf("") }
        Drawer("导入代理配置", { importKind = null }) {
            Segmented(ImportKind.entries.map { it to it.label }, currentImport) { importKind = it }
            if (notice != null) {
                Text(notice, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            when (currentImport) {
                ImportKind.File -> Capsule("选择 YAML 文件", !blocked, Proxy) {
                    picker.launch(arrayOf("application/yaml", "application/x-yaml", "text/*", "*/*"))
                }
                ImportKind.Paste -> {
                    Field(name, { name = it }, "配置名称（选填）")
                    OutlinedTextField(yaml, { yaml = it }, Modifier.fillMaxWidth(), label = { Text("YAML 内容") }, minLines = 4, maxLines = 7)
                    Capsule("导入配置", !blocked && yaml.isNotBlank(), Proxy) {
                        model.importText(name, yaml) { importKind = null }
                    }
                }
                ImportKind.Url -> {
                    Field(url, { url = it }, "HTTPS 订阅链接", type = KeyboardType.Uri)
                    Capsule("导入配置", !blocked && url.isNotBlank(), Proxy) {
                        model.importUrl(url) { importKind = null }
                    }
                }
            }
        }
    }

}

@Composable
internal fun EnrollmentPage(
    saved: Enrollment?, blocked: Boolean, errors: Map<String, String>, model: HostModel,
    save: (Enrollment, String) -> Unit,
) {
    val initial = saved ?: Enrollment()
    var server by rememberSaveable(saved) { mutableStateOf(initial.controlUrl) }
    var hostname by rememberSaveable(saved) { mutableStateOf(initial.hostname) }
    var suffix by rememberSaveable(saved) { mutableStateOf(initial.dnsSuffix) }
    var subnets by rememberSaveable(saved) { mutableStateOf(initial.routes.joinToString("\n")) }
    var secret by remember { mutableStateOf("") }
    var showSecret by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(false) }
    var touched by remember { mutableStateOf(emptySet<String>()) }
    var liveErrors by remember { mutableStateOf(emptyMap<String, String>()) }
    var confirmed by remember { mutableStateOf<Enrollment?>(null) }
    val draft = Enrollment(
        server.trim(),
        hostname.trim().lowercase(),
        suffix.trim(),
        subnets.split(Regex("[,，\\s]+")).map(String::trim).filter(String::isNotEmpty),
    )
    LaunchedEffect(draft, secret, touched) {
        if (touched.isEmpty()) return@LaunchedEffect
        delay(250)
        liveErrors = model.validateEnrollment(draft, secret.trim()).filterKeys(touched::contains)
    }
    val shownErrors = errors.filterKeys { it !in touched } + liveErrors
    LaunchedEffect(draft.controlUrl, draft.hostname) {
        history = false
        if (draft.controlUrl.isBlank() || draft.hostname.isBlank()) return@LaunchedEffect
        delay(250)
        history = try {
            model.hasTailnetState(draft)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            false
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val official = server == "https://controlplane.tailscale.com"
        FilterChip(
            selected = !official,
            onClick = {
                if (official) {
                    server = ""
                    touched = touched + "controlUrl"
                }
            },
            label = { Text("Headscale 自建") },
            enabled = !blocked,
        )
        FilterChip(
            selected = official,
            onClick = {
                server = "https://controlplane.tailscale.com"
                touched = touched + "controlUrl"
            },
            label = { Text("Tailscale 官方") },
            enabled = !blocked,
        )
    }
    Field(
        server, {
            server = it
            touched = touched + "controlUrl"
        }, "协调服务器 URL", fieldHint(shownErrors, "controlUrl"),
        placeholder = "https://headscale.example.org", type = KeyboardType.Uri, enabled = !blocked,
    )
    Field(
        hostname, {
            hostname = it.lowercase()
            touched = touched + "hostname"
        }, "本机设备名称", fieldHint(shownErrors, "hostname"),
        placeholder = "android-phone", enabled = !blocked,
    )
    Field(
        suffix, {
            suffix = it
            touched = touched + "dnsSuffix"
        }, "MagicDNS 后缀（选填）", fieldHint(shownErrors, "dnsSuffix"),
        placeholder = "home.example.org", enabled = !blocked,
    )
    OutlinedTextField(
        value = secret,
        onValueChange = {
            secret = it
            touched = touched + "authKey"
        },
        modifier = Modifier.fillMaxWidth(), label = { Text("预授权密钥（选填）") },
        singleLine = true, enabled = !blocked,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = { TextButton(onClick = { showSecret = !showSecret }) { Text(if (showSecret) "隐藏" else "显示") } },
        isError = shownErrors.containsKey("authKey"),
        supportingText = {
            Text(fieldHint(shownErrors, "authKey") ?: if (history) {
                "本地存有历史节点状态，可留空密钥尝试重连。"
            } else {
                "首次接入可填写预授权密钥。密钥仅在本次应用进程内保留。"
            })
        },
    )
    OutlinedTextField(
        value = subnets,
        onValueChange = {
            subnets = it
            touched = touched + "subnetRoutes"
        },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("接管子网（选填）") }, placeholder = { Text("192.168.80.0/24") },
        minLines = 2, maxLines = 5, enabled = !blocked, isError = shownErrors.containsKey("subnetRoutes"),
        supportingText = { Text(fieldHint(shownErrors, "subnetRoutes") ?: "每行一个 CIDR，需先在协调服务器批准。") },
    )
    Button(
        onClick = {
            touched = emptySet()
            liveErrors = emptyMap()
            save(draft, secret.trim())
        },
        enabled = !blocked,
        modifier = Modifier.fillMaxWidth(),
    ) { Text("保存组网配置") }
    if (history) {
        TextButton(onClick = { confirmed = draft }, enabled = !blocked) {
            Text("清除本地节点状态", color = MaterialTheme.colorScheme.error)
        }
    }
    confirmed?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmed = null },
            title = { Text("清除本地节点状态？") },
            text = { Text("设备「${target.hostname}」下次接入时需要重新注册。这项操作仅清除手机上的节点状态。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmed = null
                    model.resetTailnetState(target) {
                        history = false
                        secret = ""
                    }
                }) { Text("清除节点状态", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmed = null }) { Text("取消") } },
        )
    }
}

private fun fieldHint(errors: Map<String, String>, key: String): String? {
    if (key !in errors) return null
    return when (key) {
        "controlUrl" -> "输入合法的 HTTPS 地址，去掉账号、查询参数与片段。"
        "hostname" -> "输入 1–63 个小写字母、数字或连字符，首尾使用字母或数字。"
        "dnsSuffix" -> "输入合法的多级 DNS 后缀，例如 home.example.org。"
        "authKey" -> "密钥不能包含空格或换行。"
        "subnetRoutes" -> "输入有效的 IPv4 或 IPv6 CIDR。默认路由和 IPv4 映射地址不可用。"
        else -> errors[key]
    }
}

@Composable
private fun Field(
    text: String, change: (String) -> Unit, label: String, error: String? = null,
    placeholder: String = "", type: KeyboardType = KeyboardType.Text, enabled: Boolean = true,
) {
    OutlinedTextField(
        value = text, onValueChange = change, modifier = Modifier.fillMaxWidth(),
        label = { Text(label) }, isError = error != null, enabled = enabled,
        placeholder = if (placeholder.isNotEmpty()) ({ Text(placeholder) }) else null,
        supportingText = error?.let { message -> ({ Text(message) }) },
        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = type),
    )
}
