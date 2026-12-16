package dev.tunnelfusion

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler

internal data class PhysicalNetwork(
    val network: Network?,
    val interfaceName: String,
    val gateway: String,
    val dnsCsv: String,
    val privateDnsActive: Boolean,
)

internal class PhysicalNetworkObserver(
    private val connectivity: ConnectivityManager,
    private val main: Handler,
    private val changed: () -> Unit,
) {
    @Volatile
    private var preferred: Network? = null

    private var callback: ConnectivityManager.NetworkCallback? = null

    fun start() {
        if (callback != null) return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val observer = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = emit {
                if (Build.VERSION.SDK_INT >= 31) preferred = network
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = emit {}

            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = emit {}

            override fun onLost(network: Network) = emit {
                if (preferred == network) preferred = null
            }

            private fun emit(update: () -> Unit) {
                main.post {
                    if (callback === this) {
                        update()
                        changed()
                    }
                }
            }
        }
        when {
            Build.VERSION.SDK_INT >= 31 -> connectivity.registerBestMatchingNetworkCallback(request, observer, main)
            Build.VERSION.SDK_INT >= 26 -> connectivity.registerNetworkCallback(request, observer, main)
            else -> connectivity.registerNetworkCallback(request, observer)
        }
        callback = observer
    }

    fun stop() {
        val observer = callback ?: return
        callback = null
        preferred = null
        connectivity.unregisterNetworkCallback(observer)
    }

    @Suppress("DEPRECATION")
    fun snapshot(): PhysicalNetwork {
        val candidates = (listOfNotNull(preferred, connectivity.activeNetwork) + connectivity.allNetworks).distinct()
        val physical = candidates.asSequence().mapNotNull { network ->
            val caps = connectivity.getNetworkCapabilities(network)
            if (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            ) {
                network to caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            } else {
                null
            }
        }.toList()
        val network = physical.firstOrNull { it.first == preferred }?.first
            ?: physical.firstOrNull { it.second }?.first
            ?: physical.firstOrNull()?.first
        val links = network?.let(connectivity::getLinkProperties)
        val gateways = links?.routes.orEmpty().filter { it.isDefaultRoute }
            .mapNotNull { it.gateway?.takeUnless { address -> address.isAnyLocalAddress } }
        val gateway = gateways.firstOrNull { it is java.net.Inet4Address } ?: gateways.firstOrNull()
        return PhysicalNetwork(
            network = network,
            interfaceName = links?.interfaceName.orEmpty(),
            gateway = gateway?.hostAddress.orEmpty(),
            dnsCsv = links?.dnsServers?.mapNotNull { it.hostAddress }?.joinToString(",").orEmpty(),
            privateDnsActive = Build.VERSION.SDK_INT >= 28 && links?.isPrivateDnsActive == true,
        )
    }
}
