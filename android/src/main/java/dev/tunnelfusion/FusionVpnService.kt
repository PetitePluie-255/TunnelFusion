package dev.tunnelfusion

import android.app.Notification
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import dev.tunnelfusion.core.mobile.Mobile
import java.io.File
import java.net.InetAddress
import java.util.concurrent.Executors

class FusionVpnService : VpnService() {
    private val main = Handler(Looper.getMainLooper())
    @Volatile
    private var scheduled: FusionVpn.Request? = null
    private var ownsTunnel = false
    private var lastStartId = 0

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        FusionVpn.onServiceStart(this)
        val request = FusionVpn.desired
        if (request == null) {
            intent?.getParcelableExtra<Notification>(NOTIFICATION)?.let { notification ->
                startForeground(intent.getIntExtra(NOTIFICATION_ID, 0), notification)
            }
            stopWhenIdle()
            return START_NOT_STICKY
        }
        startForeground(request.notificationId, request.notification)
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
            val dns = systemDns()
            if (FusionVpn.desired !== request) return
            closeTunnel()
            val builder = Builder().setSession("TunnelFusion").setMtu(plan.mtu().toInt())
                .setBlocking(false)
                .addCidr(plan.address4(), Builder::addAddress)
                .addCidr(plan.address6(), Builder::addAddress)
                .addDnsServer(plan.nameServer4())
                .addDnsServer(plan.nameServer6())
            plan.routes().split(',').forEach { builder.addCidr(it, Builder::addRoute) }
            if (plan.searchDomains().isNotEmpty()) {
                builder.addSearchDomain(plan.searchDomains())
            }
            val home = File(noBackupFilesDir, "tunnel-core")
            checkNotNull(builder.establish()) { "Android rejected the VPN interface" }.use { tun ->
                plan.start(tun.fd.toLong(), { fd -> protect(fd.toInt()) }, home.absolutePath, dns)
                ownsTunnel = true
            }
            if (FusionVpn.desired !== request) {
                closeTunnel()
                return
            }
            main.post {
                FusionVpn.report(request, TunnelState.Running(request.config.mode))
            }
        } catch (error: Exception) {
            closeTunnel()
            main.post {
                FusionVpn.report(request, TunnelState.Failed(request.config.mode, error.message.orEmpty()))
                if (FusionVpn.desired === request) {
                    FusionVpn.clear(request)
                    stopSelf(startId)
                }
            }
        }
    }

    private fun Builder.addCidr(cidr: String, add: Builder.(InetAddress, Int) -> Builder): Builder {
        val (address, prefix) = cidr.split('/')
        return add(InetAddress.getByName(address), prefix.toInt())
    }

    @Suppress("DEPRECATION")
    private fun systemDns(): String {
        val manager = getSystemService(ConnectivityManager::class.java)
        val networks = (listOfNotNull(manager.activeNetwork) + manager.allNetworks).distinct()
        return networks.asSequence()
            .filter { manager.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true }
            .mapNotNull { network -> manager.getLinkProperties(network) }
            .map { links -> links.dnsServers.mapNotNull { it.hostAddress } }
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
            .joinToString(",")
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
        val revoked = scheduled
        main.post {
            if (scheduled === revoked && FusionVpn.desired === revoked) {
                FusionVpn.clear(revoked)
                stopWhenIdle()
            }
        }
    }

    override fun onDestroy() {
        FusionVpn.onServiceDestroy(this)
        FusionVpn.clear(scheduled)
        worker.execute {
            closeTunnel()
            main.post { FusionVpn.reportStopped() }
        }
        super.onDestroy()
    }

    private fun closeTunnel() {
        if (ownsTunnel) {
            Mobile.stop()
            ownsTunnel = false
        }
    }

    internal companion object {
        const val NOTIFICATION_ID = "dev.tunnelfusion.notificationId"
        const val NOTIFICATION = "dev.tunnelfusion.notification"
        private val worker = Executors.newSingleThreadExecutor()
    }
}
