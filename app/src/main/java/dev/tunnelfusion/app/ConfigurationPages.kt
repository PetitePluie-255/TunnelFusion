package dev.tunnelfusion.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

private enum class ImportKind(val label: String) { Paste("粘贴 YAML"), Url("订阅链接") }

@Composable
internal fun ProfilePage(
    settings: HostSettings, blocked: Boolean, notice: String?, model: HostModel, select: (String) -> Unit,
) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.importFile(uri)
    }
    var importKind by rememberSaveable { mutableStateOf<ImportKind?>(null) }
    Text("代理配置", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = { picker.launch(arrayOf("application/yaml", "application/x-yaml", "text/*", "*/*")) },
            enabled = !blocked,
        ) { Text("导入文件") }
        OutlinedButton(
            onClick = {
                model.notice.value = null
                importKind = ImportKind.Paste
            },
            enabled = !blocked,
        ) { Text("其他方式") }
    }
    if (settings.profiles.isEmpty()) {
        Text("导入 Mihomo YAML 后即可选择配置并启用代理。", color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    settings.profiles.forEach { profile ->
        val selected = profile.id == settings.selectedId
        SettingsRow(profile.name, if (selected) "当前配置" else "Mihomo YAML", if (selected) "已选用" else "选用", !blocked && !selected) {
            select(profile.id)
        }
    }
    if (importKind != null) {
        var name by rememberSaveable { mutableStateOf("") }
        var yaml by remember { mutableStateOf("") }
        var url by rememberSaveable { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { importKind = null },
            title = { Text("导入代理配置") },
            text = {
                Column(
                    Modifier.imePadding().heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ImportKind.entries.forEach { kind ->
                            FilterChip(selected = importKind == kind, onClick = { importKind = kind }, label = { Text(kind.label) })
                        }
                    }
                    if (notice != null) {
                        Text(notice, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    if (importKind == ImportKind.Paste) {
                        Field(name, { name = it }, "配置名称（选填）")
                        OutlinedTextField(yaml, { yaml = it }, Modifier.fillMaxWidth(), label = { Text("YAML 内容") }, minLines = 4, maxLines = 7)
                    } else {
                        Field(url, { url = it }, "HTTPS 订阅链接", type = KeyboardType.Uri)
                    }
                }
            },
            confirmButton = {
                val fromUrl = importKind == ImportKind.Url
                TextButton(
                    onClick = {
                        val close = { importKind = null }
                        if (fromUrl) model.importUrl(url, close) else model.importText(name, yaml, close)
                    },
                    enabled = !blocked && if (fromUrl) url.isNotBlank() else yaml.isNotBlank(),
                ) { Text("导入") }
            },
            dismissButton = { TextButton(onClick = { importKind = null }) { Text("取消") } },
        )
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
    Text("组网接入", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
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
