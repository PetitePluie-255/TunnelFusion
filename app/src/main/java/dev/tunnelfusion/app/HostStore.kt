package dev.tunnelfusion.app

import android.content.Context
import android.util.AtomicFile
import dev.tunnelfusion.AppRouting
import dev.tunnelfusion.InboundPortRule
import dev.tunnelfusion.TailnetInbound
import dev.tunnelfusion.ProxyRoutingMode
import dev.tunnelfusion.TailnetConfig
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class Quota(val upload: Long, val download: Long, val total: Long, val expires: Long?)

internal data class Profile(
    val id: String,
    val name: String,
    val yaml: String,
    val sourceUrl: String? = null,
    val updatedAtMillis: Long? = null,
    val quota: Quota? = null,
    val selectedProxies: Map<String, String> = emptyMap(),
)

internal data class DownloadedProfile(val name: String, val yaml: String, val quota: Quota?)

internal data class Enrollment(
    val controlUrl: String = "",
    val hostname: String = "",
    val dnsSuffix: String = "",
    val routes: List<String> = emptyList(),
    val inbound: TailnetInbound = TailnetInbound.Disabled,
) {
    fun config(key: String?) = TailnetConfig(controlUrl, hostname, key, dnsSuffix, routes, inbound)
}

internal data class HostSettings(
    val profiles: List<Profile> = emptyList(),
    val selectedId: String? = null,
    val enrollment: Enrollment? = null,
    val theme: String = "system",
    val routingMode: ProxyRoutingMode = ProxyRoutingMode.FOLLOW_PROFILE,
    val appRouting: AppRouting = AppRouting.All,
    val mtu: Int = 1500,
) {
    val selected get() = profiles.firstOrNull { it.id == selectedId }
}

internal class HostStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "host-settings.json"))

    suspend fun load(): HostSettings = withContext(Dispatchers.IO) {
        val bytes = try {
            file.readFully()
        } catch (_: FileNotFoundException) {
            return@withContext HostSettings()
        }
        val stored = JSONObject(bytes.toString(Charsets.UTF_8))
        val list = stored.optJSONArray("profiles") ?: JSONArray()
        HostSettings(
            profiles = List(list.length()) { index ->
                val profile = list.getJSONObject(index)
                val choices = profile.optJSONObject("selectedProxies")
                val quota = profile.optJSONObject("quota")
                Profile(
                    profile.getString("id"), profile.getString("name"), profile.getString("yaml"),
                    profile.optString("sourceUrl").ifBlank { null },
                    profile.optLong("updatedAtMillis").takeIf { it > 0 },
                    quota?.let { Quota(it.optLong("upload"), it.optLong("download"), it.optLong("total"), it.optLong("expires").takeIf { seconds -> seconds > 0 }) },
                    choices?.keys()?.asSequence()?.associateWith(choices::getString).orEmpty(),
                )
            },
            selectedId = stored.optString("selected").ifEmpty { null },
            enrollment = stored.optJSONObject("tailnet")?.let { tailnet ->
                val routes = tailnet.optJSONArray("routes") ?: JSONArray()
                Enrollment(
                    tailnet.getString("server"),
                    tailnet.getString("hostname"),
                    tailnet.optString("suffix"),
                    List(routes.length(), routes::getString),
                    readInbound(tailnet.optJSONObject("inbound")),
                )
            },
            theme = stored.optString("theme", "system"),
            routingMode = ProxyRoutingMode.entries.find { it.name == stored.optString("routingMode") }
                ?: ProxyRoutingMode.FOLLOW_PROFILE,
            appRouting = stored.optJSONObject("appRouting")?.let(::readAppRouting) ?: AppRouting.All,
            mtu = stored.optInt("mtu", 1500).takeIf { it in 1280..9000 } ?: 1500,
        )
    }

    suspend fun save(settings: HostSettings) = withContext(Dispatchers.IO) {
        val json = JSONObject()
            .put("selected", settings.selectedId)
            .put("theme", settings.theme)
            .put("routingMode", settings.routingMode.name)
            .put("appRouting", writeAppRouting(settings.appRouting))
            .put("mtu", settings.mtu)
            .put("profiles", JSONArray(settings.profiles.map {
                JSONObject().put("id", it.id).put("name", it.name).put("yaml", it.yaml)
                    .put("sourceUrl", it.sourceUrl).put("updatedAtMillis", it.updatedAtMillis)
                    .put("selectedProxies", JSONObject(it.selectedProxies))
                    .put("quota", it.quota?.let { quota ->
                        JSONObject().put("upload", quota.upload).put("download", quota.download)
                            .put("total", quota.total).put("expires", quota.expires)
                    })
            }))
            .put("tailnet", settings.enrollment?.let {
                JSONObject().put("server", it.controlUrl).put("hostname", it.hostname)
                    .put("suffix", it.dnsSuffix).put("routes", JSONArray(it.routes))
                    .put("inbound", writeInbound(it.inbound))
            })
        val out = file.startWrite()
        try {
            out.write(json.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(out)
        } catch (error: Exception) {
            file.failWrite(out)
            throw error
        }
    }
}

internal const val maxProfileBytes = 2 * 1024 * 1024

internal fun InputStream.readProfile(): String {
    val buffer = ByteArray(maxProfileBytes + 1)
    var size = 0
    while (size < buffer.size) {
        val count = read(buffer, size, buffer.size - size)
        if (count < 0) break
        size += count
    }
    require(size <= maxProfileBytes) { "YAML 文件超过 2 MB" }
    return Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(buffer, 0, size))
        .toString().removePrefix("\uFEFF")
}

internal fun downloadProfile(address: String): DownloadedProfile {
    var uri = URI(address.trim())
    repeat(5) {
        require(uri.scheme.equals("https", ignoreCase = true) && uri.host != null && uri.userInfo == null) {
            "请输入有效的 HTTPS 订阅链接"
        }
        val connection = uri.toURL().openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 12_000
        connection.readTimeout = 12_000
        try {
            val status = connection.responseCode
            if (status in 300..399) {
                val next = connection.getHeaderField("Location") ?: error("订阅下载失败（HTTP $status）")
                uri = uri.resolve(next)
            } else {
                require(status in 200..299) { "订阅下载失败（HTTP $status）" }
                val disposition = connection.getHeaderField("Content-Disposition").orEmpty()
                val fromHeader = disposition.split(';')
                    .firstOrNull { it.trim().startsWith("filename=", ignoreCase = true) }
                    ?.substringAfter('=')?.trim()?.trim('"')?.substringAfterLast('/')
                val name = fromHeader?.takeIf(String::isNotBlank)
                    ?: uri.path.substringAfterLast('/').ifBlank { uri.host }
                val quota = parseQuota(connection.getHeaderField("Subscription-Userinfo"))
                return DownloadedProfile(name, connection.inputStream.use(InputStream::readProfile), quota)
            }
        } finally {
            connection.disconnect()
        }
    }
    error("订阅下载失败（重定向过多）")
}


private fun parseQuota(header: String?): Quota? {
    val fields = header?.split(';')?.mapNotNull {
        val key = it.substringBefore('=').trim().lowercase()
        val value = it.substringAfter('=', "").trim().toLongOrNull() ?: return@mapNotNull null
        key to value.coerceAtLeast(0)
    }?.toMap().orEmpty()
    if (fields.isEmpty()) return null
    return Quota(fields["upload"] ?: 0, fields["download"] ?: 0, fields["total"] ?: 0, fields["expire"]?.takeIf { it > 0 })
}

private fun readInbound(json: JSONObject?): TailnetInbound {
    val ports = json?.optJSONArray("rules") ?: JSONArray()
    val rules = List(ports.length()) { index ->
        val rule = ports.getJSONObject(index)
        InboundPortRule(rule.getInt("tailnetPort"), rule.getInt("localPort"))
    }
    return when (json?.optString("mode")) {
        "allow_list" -> TailnetInbound.AllowList(rules)
        "allow_all" -> TailnetInbound.AllowAll(rules)
        else -> TailnetInbound.Disabled
    }
}

private fun writeInbound(policy: TailnetInbound): JSONObject {
    val (mode, rules) = when (policy) {
        TailnetInbound.Disabled -> "disabled" to emptyList()
        is TailnetInbound.AllowList -> "allow_list" to policy.rules
        is TailnetInbound.AllowAll -> "allow_all" to policy.overrides
    }
    return JSONObject().put("mode", mode).put("rules", JSONArray(rules.map {
        JSONObject().put("tailnetPort", it.tailnetPort).put("localPort", it.localPort)
    }))
}

private fun readAppRouting(json: JSONObject): AppRouting {
    val items = json.optJSONArray("packages") ?: JSONArray()
    val names = List(items.length(), items::getString).toSet()
    return when (json.optString("mode")) {
        "bypass" -> AppRouting.BypassSelected(names)
        "only" -> AppRouting.OnlySelected(names)
        else -> AppRouting.All
    }
}

private fun writeAppRouting(routing: AppRouting): JSONObject = when (routing) {
    AppRouting.All -> JSONObject().put("mode", "all")
    is AppRouting.BypassSelected -> JSONObject().put("mode", "bypass").put("packages", JSONArray(routing.packages))
    is AppRouting.OnlySelected -> JSONObject().put("mode", "only").put("packages", JSONArray(routing.packages))
}
