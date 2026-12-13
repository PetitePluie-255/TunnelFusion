package dev.tunnelfusion.app

import android.content.Context
import android.util.AtomicFile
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

internal data class Profile(val id: String, val name: String, val yaml: String)

internal data class Enrollment(
    val controlUrl: String = "",
    val hostname: String = "",
    val dnsSuffix: String = "",
    val routes: List<String> = emptyList(),
) {
    fun config(key: String?) = TailnetConfig(controlUrl, hostname, key, dnsSuffix, routes)
}

internal data class HostSettings(
    val profiles: List<Profile> = emptyList(),
    val selectedId: String? = null,
    val enrollment: Enrollment? = null,
    val theme: String = "system",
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
                Profile(profile.getString("id"), profile.getString("name"), profile.getString("yaml"))
            },
            selectedId = stored.optString("selected").ifEmpty { null },
            enrollment = stored.optJSONObject("tailnet")?.let { tailnet ->
                val routes = tailnet.optJSONArray("routes") ?: JSONArray()
                Enrollment(
                    tailnet.getString("server"),
                    tailnet.getString("hostname"),
                    tailnet.optString("suffix"),
                    List(routes.length(), routes::getString),
                )
            },
            theme = stored.optString("theme", "system"),
        )
    }

    suspend fun save(settings: HostSettings) = withContext(Dispatchers.IO) {
        val json = JSONObject()
            .put("selected", settings.selectedId)
            .put("theme", settings.theme)
            .put("profiles", JSONArray(settings.profiles.map {
                JSONObject().put("id", it.id).put("name", it.name).put("yaml", it.yaml)
            }))
            .put("tailnet", settings.enrollment?.let {
                JSONObject().put("server", it.controlUrl).put("hostname", it.hostname)
                    .put("suffix", it.dnsSuffix).put("routes", JSONArray(it.routes))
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

internal fun downloadProfile(address: String): Pair<String, String> {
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
                val name = uri.path.substringAfterLast('/').ifBlank { uri.host }
                return name to connection.inputStream.use(InputStream::readProfile)
            }
        } finally {
            connection.disconnect()
        }
    }
    error("订阅下载失败（重定向过多）")
}
