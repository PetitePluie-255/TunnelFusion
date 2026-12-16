package dev.tunnelfusion

import android.app.Notification
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import dev.tunnelfusion.core.mobile.Mobile
import java.net.InetAddress
import java.util.concurrent.Executors

class FusionVpnService : VpnService() {
    private val main = Handler(Looper.getMainLooper())
    private var scheduled: FusionVpn.Request? = null
    private val networks by lazy {
        PhysicalNetworkObserver(getSystemService(ConnectivityManager::class.java), main) {
            worker.execute { syncNetwork() }
        }
    }
    private var activeBuilderKey: BuilderKey? = null
    private var activeRequest: FusionVpn.Request? = null
    private var appliedNetwork: PhysicalNetwork? = null
    private var lastStartId = 0

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        FusionVpn.onServiceStart(this)
        val request = FusionVpn.desired
        if (request == null) {
            val id = intent?.getIntExtra(NOTIFICATION_ID, 0) ?: 0
            val notification = intent?.getParcelableExtra<Notification>(NOTIFICATION)
            if (id > 0 && notification != null) {
                startForeground(id, notification)
            }
            stopWhenIdle()
            return START_NOT_STICKY
        }
        startForeground(request.notificationId, request.notification)
        networks.start()
        if (scheduled !== request) {
            scheduled = request
            worker.execute { apply(request, startId) }
        }
        return START_NOT_STICKY
    }

    private fun apply(request: FusionVpn.Request, startId: Int) {
        if (FusionVpn.desired !== request) return
        try {
            val plan = Mobile.buildPlan(request.config.json())
            if (FusionVpn.desired !== request) return
            val builder = Builder().setSession("TunnelFusion").setMtu(plan.mtu().toInt())
            val builderKey = builder.configureApps(request.config.appRouting, plan.mtu().toInt())
            if (owner === this && builderKey == activeBuilderKey) {
                val updated = plan.tryUpdateInboundOnly() || if (plan.canReconfigure()) {
                    plan.reconfigure()
                    true
                } else {
                    false
                }
                if (updated) {
                    activeRequest = request
                    reportRunning(request)
                    return
                }
            }
            val network = networks.snapshot()
            owner?.closeTunnel()
            builder.setBlocking(false)
                .addCidr(plan.address4(), Builder::addAddress)
                .addCidr(plan.address6(), Builder::addAddress)
                .addDnsServer(plan.nameServer4())
                .addDnsServer(plan.nameServer6())
            plan.routes().split(',').forEach { builder.addCidr(it, Builder::addRoute) }
            plan.searchDomains().split(',').filter(String::isNotEmpty).forEach { domain ->
                builder.addSearchDomain(domain)
            }
            checkNotNull(builder.establish()) { "Android rejected the VPN interface" }.use { tun ->
                plan.start(
                    tun.fd.toLong(), { fd -> protect(fd.toInt()) }, tunnelHome.absolutePath,
                    network.interfaceName, network.gateway, network.dnsCsv,
                )
                owner = this
                activeBuilderKey = builderKey
                activeRequest = request
                syncNetwork(network)
            }
            if (FusionVpn.desired !== request) {
                closeTunnel()
                return
            }
            reportRunning(request)
        } catch (error: Exception) {
            val previous = activeRequest
            if (owner === this && previous != null) {
                main.post {
                    if (FusionVpn.restoreAfterFailedUpdate(request, previous, error.message.orEmpty())) {
                        scheduled = previous
                        startForeground(previous.notificationId, previous.notification)
                    }
                }
                return
            }
            main.post {
                FusionVpn.report(request, TunnelState.Failed(request.config.mode, error.message.orEmpty()))
                if (FusionVpn.desired === request) {
                    FusionVpn.clear(request)
                    stopSelf(startId)
                }
            }
        }
    }

    private data class BuilderKey(val onlySelected: Boolean, val packages: Set<String>, val mtu: Int)

    private fun Builder.configureApps(routing: AppRouting, mtu: Int): BuilderKey {
        val onlySelected = routing is AppRouting.OnlySelected
        val configured = when (routing) {
            AppRouting.All -> emptySet()
            is AppRouting.BypassSelected -> routing.packages
            is AppRouting.OnlySelected -> routing.packages - packageName
        }
        val installed = configured.filterTo(mutableSetOf()) { name ->
            try {
                if (onlySelected) addAllowedApplication(name) else addDisallowedApplication(name)
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
        }
        require(!onlySelected || installed.isNotEmpty()) { "Select at least one installed application for the VPN" }
        return BuilderKey(onlySelected, installed, mtu)
    }

    private fun Builder.addCidr(cidr: String, add: Builder.(InetAddress, Int) -> Builder): Builder {
        val (address, prefix) = cidr.split('/')
        return add(InetAddress.getByName(address), prefix.toInt())
    }

    private fun reportRunning(request: FusionVpn.Request) {
        main.post { FusionVpn.report(request, TunnelState.Running(request.config.mode)) }
    }

    private fun syncNetwork(snapshot: PhysicalNetwork? = null) {
        if (owner !== this) return
        val network = snapshot ?: networks.snapshot()
        if (appliedNetwork == network) return
        setUnderlyingNetworks(network.network?.let { arrayOf(it) })
        Mobile.updateNetwork(network.interfaceName, network.gateway, network.dnsCsv)
        appliedNetwork = network
        FusionVpn.updatePrivateDns(network.privateDnsActive)
    }

    internal fun stopWhenIdle() {
        val startId = lastStartId
        worker.execute {
            if (FusionVpn.desired == null) {
                closeTunnel()
                main.post {
                    if (FusionVpn.desired == null) {
                        stopSelf(startId)
                        FusionVpn.reportStopped()
                    }
                }
            }
        }
    }

    override fun onRevoke() {
        val revoked = FusionVpn.desired ?: return
        main.post {
            if (FusionVpn.revoke(this, revoked)) {
                stopWhenIdle()
            }
        }
    }

    override fun onDestroy() {
        networks.stop()
        FusionVpn.onServiceDestroy(this)
        FusionVpn.clear(scheduled)
        worker.execute {
            closeTunnel()
            main.post { FusionVpn.reportStopped() }
        }
        super.onDestroy()
    }

    private fun closeTunnel() {
        if (owner === this) {
            Mobile.stop()
            owner = null
            activeBuilderKey = null
            activeRequest = null
            appliedNetwork = null
            FusionVpn.updatePrivateDns(false)
        }
    }

    internal companion object {
        const val NOTIFICATION_ID = "dev.tunnelfusion.notificationId"
        const val NOTIFICATION = "dev.tunnelfusion.notification"
        private var owner: FusionVpnService? = null
        private val worker = Executors.newSingleThreadExecutor()
    }
}
