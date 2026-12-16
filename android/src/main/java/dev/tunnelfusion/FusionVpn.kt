package dev.tunnelfusion

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Looper
import dev.tunnelfusion.core.mobile.Mobile
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class InboundPortRule(val tailnetPort: Int, val localPort: Int = tailnetPort)

sealed interface TailnetInbound {
    data object Disabled : TailnetInbound
    data class AllowList(val rules: List<InboundPortRule>) : TailnetInbound
    data class AllowAll(val overrides: List<InboundPortRule> = emptyList()) : TailnetInbound
}

class TailnetConfig(
    val controlUrl: String,
    val hostname: String,
    val authKey: String? = null,
    val dnsSuffix: String = "",
    subnetRoutes: List<String> = emptyList(),
    inbound: TailnetInbound = TailnetInbound.Disabled,
) {
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        controlUrl: String,
        hostname: String,
        authKey: String? = null,
        dnsSuffix: String = "",
        subnetRoutes: List<String> = emptyList(),
    ) : this(controlUrl, hostname, authKey, dnsSuffix, subnetRoutes, TailnetInbound.Disabled)

    val inbound: TailnetInbound = when (inbound) {
        TailnetInbound.Disabled -> inbound
        is TailnetInbound.AllowList -> inbound.copy(rules = inbound.rules.toList())
        is TailnetInbound.AllowAll -> inbound.copy(overrides = inbound.overrides.toList())
    }
    val subnetRoutes: List<String> = subnetRoutes.toList()

    internal fun json() = JSONObject()
        .put("controlUrl", controlUrl)
        .put("hostname", hostname)
        .put("authKey", authKey.orEmpty())
        .put("domain", dnsSuffix)
        .put("subnetRoutes", JSONArray(subnetRoutes))
        .put("inbound", inbound.json())
}

private fun TailnetInbound.json(): JSONObject {
    val (mode, rules) = when (this) {
        TailnetInbound.Disabled -> "disabled" to emptyList()
        is TailnetInbound.AllowList -> "allow_list" to rules
        is TailnetInbound.AllowAll -> "allow_all" to overrides
    }
    return JSONObject().put("mode", mode).put("rules", JSONArray(rules.map {
        JSONObject().put("tailnetPort", it.tailnetPort).put("localPort", it.localPort)
    }))
}

enum class ProxyRoutingMode { FOLLOW_PROFILE, RULE, GLOBAL, DIRECT }

sealed interface AppRouting {
    data object All : AppRouting
    data class BypassSelected(val packages: Set<String>) : AppRouting
    data class OnlySelected(val packages: Set<String>) : AppRouting
}

class TunnelConfig(
    val proxyYaml: String? = null,
    val tailnet: TailnetConfig? = null,
    val profileId: String? = null,
    selectedProxies: Map<String, String> = emptyMap(),
    val routingMode: ProxyRoutingMode = ProxyRoutingMode.FOLLOW_PROFILE,
    appRouting: AppRouting = AppRouting.All,
    val mtu: Int = 1500,
) {
    val selectedProxies = selectedProxies.toMap()
    val appRouting = when (appRouting) {
        AppRouting.All -> appRouting
        is AppRouting.BypassSelected -> appRouting.copy(packages = appRouting.packages.toSet())
        is AppRouting.OnlySelected -> appRouting.copy(packages = appRouting.packages.toSet())
    }
    val mode = when {
        proxyYaml != null && tailnet != null -> TunnelMode.PROXY_AND_TAILNET
        proxyYaml != null -> TunnelMode.PROXY
        tailnet != null -> TunnelMode.TAILNET
        else -> throw IllegalArgumentException("Set a proxy profile or Tailnet configuration")
    }

    internal fun json() = JSONObject()
        .put("proxyYaml", proxyYaml ?: JSONObject.NULL)
        .put("tailnet", tailnet?.json() ?: JSONObject.NULL)
        .put("profileId", profileId ?: JSONObject.NULL)
        .put("selectedProxies", JSONObject(selectedProxies))
        .put("routingMode", routingMode.name.lowercase())
        .put("mtu", mtu)
        .toString()
}

enum class TunnelMode { PROXY, TAILNET, PROXY_AND_TAILNET }

sealed interface TunnelState {
    data object Stopped : TunnelState
    data object Revoked : TunnelState
    data class Starting(val mode: TunnelMode) : TunnelState
    data class Running(val mode: TunnelMode) : TunnelState
    data object Stopping : TunnelState
    data class Failed(val mode: TunnelMode, val message: String) : TunnelState
    data class UpdateFailed(
        val activeMode: TunnelMode,
        val requestedMode: TunnelMode,
        val message: String,
    ) : TunnelState
}

object FusionVpn {
    private val mutableState = MutableStateFlow<TunnelState>(TunnelState.Stopped)
    val state = mutableState.asStateFlow()
    private val mutablePrivateDnsActive = MutableStateFlow(false)
    val privateDnsActive = mutablePrivateDnsActive.asStateFlow()

    internal fun updatePrivateDns(active: Boolean) {
        mutablePrivateDnsActive.value = active
    }

    @Volatile
    internal var desired: Request? = null
        private set

    private var awaitingService = false
    private var service: FusionVpnService? = null

    internal class Request(
        val config: TunnelConfig,
        val notificationId: Int,
        val notification: Notification,
    )

    suspend fun validateProxyProfile(yaml: String) = withContext(Dispatchers.IO) {
        Mobile.validateProxyProfile(yaml)
    }

    suspend fun validateTailnetConfig(config: TailnetConfig): Map<String, String> = withContext(Dispatchers.IO) {
        val fields = JSONObject(Mobile.validateTailnetConfig(config.json().toString()))
        fields.keys().asSequence().associateWith(fields::getString)
    }

    suspend fun hasTailnetState(context: Context, controlUrl: String, hostname: String): Boolean =
        withContext(Dispatchers.IO) {
            Mobile.hasTailnetState(context.tunnelHome.absolutePath, controlUrl, hostname)
        }

    suspend fun resetTailnetState(context: Context, controlUrl: String, hostname: String): Boolean =
        withContext(Dispatchers.IO) {
            Mobile.resetTailnetState(context.tunnelHome.absolutePath, controlUrl, hostname)
        }

    suspend fun tailnetStatus(): String = withContext(Dispatchers.IO) { Mobile.tailnetStatus() }
    suspend fun trafficSummary(): String = withContext(Dispatchers.IO) { Mobile.trafficSummary() }
    suspend fun connectionsSnapshot(): String = withContext(Dispatchers.IO) { Mobile.connectionsSnapshot() }
    suspend fun closeConnection(id: String): Boolean = withContext(Dispatchers.IO) { Mobile.closeConnection(id) }
    suspend fun closeAllConnections(): Long = withContext(Dispatchers.IO) { Mobile.closeAllConnections() }
    suspend fun proxyGroups(): String = withContext(Dispatchers.IO) { Mobile.proxyGroups() }
    suspend fun selectProxy(group: String, member: String) = withContext(Dispatchers.IO) { Mobile.selectProxy(group, member) }
    suspend fun urlTestGroup(group: String, url: String = "", timeoutMs: Long = 5000): String =
        withContext(Dispatchers.IO) { Mobile.urlTestGroup(group, url, timeoutMs) }
    suspend fun readLogs(afterSequence: Long): String = withContext(Dispatchers.IO) { Mobile.readLogs(afterSequence) }
    suspend fun clearLogs() = withContext(Dispatchers.IO) { Mobile.clearLogs() }

    fun prepare(context: Context): Intent? = VpnService.prepare(context)

    fun start(context: Context, config: TunnelConfig, notificationId: Int, notification: Notification) {
        checkMainThread()
        require(notificationId > 0) { "A positive foreground notification ID is required" }
        check(prepare(context) == null) { "Android VPN permission is required" }
        val intent = Intent(context, FusionVpnService::class.java)
            .putExtra(FusionVpnService.NOTIFICATION_ID, notificationId)
            .putExtra(FusionVpnService.NOTIFICATION, notification)
        if (Build.VERSION.SDK_INT >= 26) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
        awaitingService = true
        desired = Request(config, notificationId, notification)
        mutableState.value = TunnelState.Starting(config.mode)
    }

    fun stop() {
        checkMainThread()
        desired = null
        mutableState.value = TunnelState.Stopping
        val runningService = service
        if (runningService != null) {
            runningService.stopWhenIdle()
        } else if (!awaitingService) {
            reportStopped()
        }
    }

    internal fun onServiceStart(service: FusionVpnService) {
        this.service = service
        awaitingService = false
    }

    internal fun onServiceDestroy(service: FusionVpnService) {
        if (this.service === service) {
            this.service = null
        }
    }

    internal fun report(request: Request, state: TunnelState) {
        checkMainThread()
        if (desired === request) {
            mutableState.value = state
        }
    }

    internal fun clear(request: Request?) {
        checkMainThread()
        if (desired === request) {
            desired = null
        }
    }

    internal fun restoreAfterFailedUpdate(failed: Request, previous: Request, message: String): Boolean {
        checkMainThread()
        if (desired !== failed) return false
        desired = previous
        mutableState.value = TunnelState.UpdateFailed(previous.config.mode, failed.config.mode, message)
        return true
    }

    internal fun revoke(service: FusionVpnService, request: Request): Boolean {
        checkMainThread()
        if (this.service !== service || desired !== request) return false
        desired = null
        mutableState.value = TunnelState.Revoked
        return true
    }

    internal fun reportStopped() {
        checkMainThread()
        if (desired == null &&
            mutableState.value !is TunnelState.Failed &&
            mutableState.value != TunnelState.Revoked
        ) {
            mutableState.value = TunnelState.Stopped
        }
    }

    private fun checkMainThread() {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Call FusionVpn on the main thread" }
    }
}

internal val Context.tunnelHome: File get() = File(noBackupFilesDir, "tunnel-core")
