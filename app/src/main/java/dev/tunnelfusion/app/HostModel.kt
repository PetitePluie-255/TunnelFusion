package dev.tunnelfusion.app

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.tunnelfusion.AppRouting
import dev.tunnelfusion.ProxyRoutingMode
import dev.tunnelfusion.FusionVpn
import dev.tunnelfusion.TunnelConfig
import dev.tunnelfusion.TunnelMode
import dev.tunnelfusion.TunnelState
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class Page(val title: String) {
    Home("总览"), Proxy("代理"), Tailnet("组网"), Settings("设置"),
}

internal fun TunnelMode?.hasProxy() = this == TunnelMode.PROXY || this == TunnelMode.PROXY_AND_TAILNET

internal fun TunnelMode?.hasTailnet() = this == TunnelMode.TAILNET || this == TunnelMode.PROXY_AND_TAILNET

internal fun TunnelState.activeMode(): TunnelMode? = when (this) {
    is TunnelState.Running -> mode
    is TunnelState.UpdateFailed -> activeMode
    else -> null
}

internal class HostModel(application: Application) : AndroidViewModel(application) {
    private val store = HostStore(application)
    val settings = MutableStateFlow(HostSettings())
    val state = FusionVpn.state
    val page = MutableStateFlow(Page.Home)
    val notice = MutableStateFlow<String?>(null)
    val busy = MutableStateFlow(true)
    val formErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    private var enrollmentKey: String? = null
    private var permissionRequest: Launch? = null
    private var applying: Launch? = null

    private data class Launch(
        val config: TunnelConfig,
        val settings: HostSettings,
        val authKey: String?,
    )

    init {
        viewModelScope.launch {
            try {
                settings.value = store.load()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                notice.value = "无法读取本地配置"
            } finally {
                busy.value = false
            }
            state.collect { current ->
                val request = applying ?: return@collect
                when (current) {
                    is TunnelState.Running -> if (current.mode == request.config.mode) {
                        applying = null
                        enrollmentKey = request.authKey
                        proxyRevision.value++
                        busy.value = true
                        try {
                            if (!persist(request.settings)) {
                                settings.value = request.settings
                            }
                        } finally {
                            busy.value = false
                        }
                    }
                    is TunnelState.Failed, is TunnelState.UpdateFailed, TunnelState.Revoked, TunnelState.Stopped -> {
                        applying = null
                    }
                    else -> Unit
                }
            }
        }
    }

    fun selectPage(next: Page) {
        page.value = next
        notice.value = null
    }

    fun toggle(proxy: Boolean? = null, tailnet: Boolean? = null, authorize: (Intent) -> Unit) {
        if (busy.value || state.value is TunnelState.Starting || state.value == TunnelState.Stopping) return
        val active = state.value.activeMode()
        val wantsProxy = proxy ?: active.hasProxy()
        val wantsTailnet = tailnet ?: active.hasTailnet()
        if (!wantsProxy && !wantsTailnet) {
            stop()
            return
        }
        request(settings.value, enrollmentKey, wantsProxy, wantsTailnet, authorize)
    }

    fun stop() {
        permissionRequest = null
        applying = null
        notice.value = null
        FusionVpn.stop()
    }

    fun selectProfile(id: String, authorize: (Intent) -> Unit) {
        val updated = settings.value.copy(selectedId = id)
        val active = state.value.activeMode()
        if (active.hasProxy()) {
            request(updated, enrollmentKey, true, active.hasTailnet(), authorize)
        } else {
            work { persist(updated) }
        }
    }

    fun importFile(uri: Uri) {
        work {
            val context = getApplication<Application>()
            val (name, yaml) = withContext(Dispatchers.IO) {
                val resolver = context.contentResolver
                val name = resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }.orEmpty()
                val yaml = resolver.openInputStream(uri)?.use { it.readProfile() }
                    ?: error("无法读取所选文件")
                name to yaml
            }
            addProfile(name, yaml)
        }
    }

    fun importText(name: String, yaml: String, completed: () -> Unit) {
        work { if (addProfile(name, yaml)) completed() }
    }

    fun importUrl(url: String, completed: () -> Unit) {
        work {
            val downloaded = withContext(Dispatchers.IO) { downloadProfile(url) }
            if (addProfile(downloaded.name, downloaded.yaml, url.trim(), downloaded.quota)) completed()
        }
    }

    private suspend fun addProfile(name: String, raw: String, sourceUrl: String? = null, quota: Quota? = null): Boolean {
        val yaml = raw.removePrefix("\uFEFF")
        require(yaml.toByteArray().size <= maxProfileBytes) { "YAML 文件超过 2 MB" }
        try {
            FusionVpn.validateProxyProfile(yaml)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            error("无法导入，请检查 Mihomo YAML 格式")
        }
        val profile = Profile(
            UUID.randomUUID().toString(),
            name.trim().removeSuffix(".yaml").removeSuffix(".yml").take(80).ifBlank { "本地配置" },
            yaml, sourceUrl, System.currentTimeMillis(), quota,
        )
        val current = settings.value
        val added = persist(current.copy(
            profiles = current.profiles + profile,
            selectedId = current.selectedId ?: profile.id,
        ))
        if (added) notice.value = "已导入 ${profile.name}"
        return added
    }

    fun saveEnrollment(entry: Enrollment, key: String, authorize: (Intent) -> Unit) {
        work {
            val previous = settings.value.enrollment
            val sameIdentity = previous != null && previous.controlUrl == entry.controlUrl && previous.hostname == entry.hostname
            val auth = key.ifBlank { null } ?: enrollmentKey.takeIf { sameIdentity }
            val problems = FusionVpn.validateTailnetConfig(entry.config(auth))
            formErrors.value = problems
            if (problems.isNotEmpty()) return@work
            val updated = settings.value.copy(enrollment = entry)
            val active = state.value.activeMode()
            if (active.hasTailnet()) {
                request(updated, auth, active.hasProxy(), true, authorize)
            } else if (persist(updated)) {
                enrollmentKey = auth
                notice.value = "已保存组网配置"
            }
        }
    }

    suspend fun validateEnrollment(entry: Enrollment, key: String): Map<String, String> =
        FusionVpn.validateTailnetConfig(entry.config(key.ifBlank { null }))

    suspend fun hasTailnetState(entry: Enrollment): Boolean =
        FusionVpn.hasTailnetState(getApplication(), entry.controlUrl, entry.hostname)

    fun resetTailnetState(entry: Enrollment, completed: () -> Unit) {
        work {
            val removed = try {
                FusionVpn.resetTailnetState(getApplication(), entry.controlUrl, entry.hostname)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                error(when {
                    error.message?.contains("in use") == true -> "该组网身份正在使用，请先关闭组网"
                    error.message?.contains("proxy providers") == true -> "无法确认身份是否空闲，请先关闭使用动态节点的代理通路"
                    else -> "无法清除本地节点状态"
                })
            }
            if (removed && settings.value.enrollment?.let { it.controlUrl == entry.controlUrl && it.hostname == entry.hostname } == true) {
                enrollmentKey = null
            }
            completed()
            notice.value = if (removed) "已清除本地节点状态" else "没有可清除的本地节点状态"
        }
    }

    val proxyRevision = MutableStateFlow(0)

    fun chooseProxy(group: String, member: String) {
        work {
            val current = settings.value
            val profile = current.selected ?: return@work
            FusionVpn.selectProxy(group, member)
            persist(current.copy(profiles = current.profiles.map {
                if (it.id == profile.id) it.copy(selectedProxies = it.selectedProxies + (group to member)) else it
            }))
            proxyRevision.value++
        }
    }

    fun testProxyGroup(group: String) {
        work {
            FusionVpn.urlTestGroup(group)
            proxyRevision.value++
        }
    }

    fun refreshProfile(profile: Profile, authorize: (Intent) -> Unit) {
        work {
            val url = profile.sourceUrl ?: return@work
            val data = withContext(Dispatchers.IO) { downloadProfile(url) }
            FusionVpn.validateProxyProfile(data.yaml)
            val current = settings.value
            val updated = current.copy(profiles = current.profiles.map {
                if (it.id == profile.id) it.copy(yaml = data.yaml, quota = data.quota, updatedAtMillis = System.currentTimeMillis()) else it
            })
            if (profile.id == current.selectedId && state.value.activeMode().hasProxy()) {
                applySettings(updated, authorize)
            } else if (persist(updated)) {
                notice.value = "订阅已更新"
            }
        }
    }

    fun deleteProfile(id: String) {
        work {
            val current = settings.value
            if (id == current.selectedId && state.value.activeMode().hasProxy()) {
                error("请先切换订阅或关闭代理通路")
            }
            val profiles = current.profiles.filterNot { it.id == id }
            persist(current.copy(profiles = profiles, selectedId = if (id == current.selectedId) profiles.firstOrNull()?.id else current.selectedId))
        }
    }

    fun setRoutingMode(mode: ProxyRoutingMode, authorize: (Intent) -> Unit) =
        work { applySettings(settings.value.copy(routingMode = mode), authorize) }

    fun updateVpnSettings(routing: AppRouting, mtu: Int, authorize: (Intent) -> Unit) =
        work { applySettings(settings.value.copy(appRouting = routing, mtu = mtu), authorize) }

    fun adoptRoute(route: String, authorize: (Intent) -> Unit) {
        val enrollment = settings.value.enrollment ?: return
        saveEnrollment(enrollment.copy(routes = (enrollment.routes + route).distinct()), "", authorize)
    }

    fun adoptDnsSuffix(suffix: String, authorize: (Intent) -> Unit) {
        val enrollment = settings.value.enrollment ?: return
        if (state.value.activeMode().hasTailnet() && enrollment.dnsSuffix.isBlank()) {
            saveEnrollment(enrollment.copy(dnsSuffix = suffix), "", authorize)
        }
    }

    fun closeFlow(id: String?) {
        work {
            if (id == null) FusionVpn.closeAllConnections() else FusionVpn.closeConnection(id)
        }
    }

    private suspend fun applySettings(updated: HostSettings, authorize: (Intent) -> Unit) {
        val mode = state.value.activeMode()
        if (mode == null) persist(updated) else request(updated, enrollmentKey, mode.hasProxy(), mode.hasTailnet(), authorize)
    }

    fun selectTheme(theme: String) {
        work { persist(settings.value.copy(theme = theme)) }
    }

    fun onAuthorizationResult() {
        val request = permissionRequest ?: return
        permissionRequest = null
        if (FusionVpn.prepare(getApplication()) == null) {
            launch(request)
        } else {
            notice.value = "VPN 未获授权"
        }
    }

    private fun request(
        settings: HostSettings,
        authKey: String?,
        wantsProxy: Boolean,
        wantsTailnet: Boolean,
        authorize: (Intent) -> Unit,
    ) {
        if (wantsProxy && settings.selected == null) {
            page.value = Page.Proxy
            notice.value = "先导入代理 YAML，再开启公网代理"
            return
        }
        if (wantsTailnet && settings.enrollment == null) {
            page.value = Page.Tailnet
            notice.value = "先保存接入配置，再开启私有组网"
            return
        }
        notice.value = null
        val request = Launch(
            TunnelConfig(
                proxyYaml = settings.selected?.yaml?.takeIf { wantsProxy },
                tailnet = settings.enrollment?.takeIf { wantsTailnet }?.config(authKey),
                profileId = settings.selectedId?.takeIf { wantsProxy },
                selectedProxies = settings.selected?.selectedProxies.orEmpty(),
                routingMode = settings.routingMode,
                appRouting = settings.appRouting,
                mtu = settings.mtu,
            ),
            settings,
            authKey,
        )
        val permission = FusionVpn.prepare(getApplication())
        if (permission == null) {
            launch(request)
        } else {
            permissionRequest = request
            authorize(permission)
        }
    }

    private fun launch(request: Launch) {
        val app = getApplication<Application>()
        try {
            applying = request
            FusionVpn.start(app, request.config, 1, vpnNotification(app))
        } catch (error: Exception) {
            applying = null
            notice.value = "无法启动 VPN，请检查授权后重试"
        }
    }

    private suspend fun persist(updated: HostSettings): Boolean {
        return try {
            store.save(updated)
            settings.value = updated
            true
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            notice.value = "无法保存本地设置"
            false
        }
    }

    private fun work(action: suspend () -> Unit) {
        if (busy.value || state.value is TunnelState.Starting || state.value == TunnelState.Stopping) return
        busy.value = true
        notice.value = null
        viewModelScope.launch {
            try {
                action()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                notice.value = error.message?.takeIf {
                    it.startsWith("请输入") || it.startsWith("订阅下载失败") ||
                        it.startsWith("YAML 文件") || it.startsWith("无法") || it.startsWith("该组网") || it.startsWith("请先")
                } ?: "操作未完成，请检查输入后重试"
            } finally {
                busy.value = false
            }
        }
    }
}
