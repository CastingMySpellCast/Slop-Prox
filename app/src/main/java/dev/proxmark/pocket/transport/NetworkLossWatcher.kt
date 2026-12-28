package dev.proxmark.pocket.transport

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest

/**
 * Tells when the phone loses a network. A reader reached over it then goes silent,
 * which the client does not notice before a command times out.
 */
internal class NetworkLossWatcher(private val context: Context) {
    private var callback: ConnectivityManager.NetworkCallback? = null

    private val manager get() = context.getSystemService(ConnectivityManager::class.java)

    @Synchronized
    fun start(onNetworkLost: () -> Unit) = watch(onNetworkLost) {}

    /** Also calls [onChanged] when a network appears or its addresses change. */
    @Synchronized
    fun watch(onNetworkLost: () -> Unit, onChanged: () -> Unit) {
        stop()
        val watching = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                onNetworkLost()
                onChanged()
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = onChanged()
        }
        // any network: a reader on a Wi-Fi without internet is not on the default one
        val request = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        runCatching {
            manager?.registerNetworkCallback(request, watching)
            callback = watching
        }
    }

    @Synchronized
    fun stop() {
        val current = callback ?: return
        callback = null
        runCatching { manager?.unregisterNetworkCallback(current) }
    }
}
