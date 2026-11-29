package app.qitou.bridge

import android.net.ConnectivityManager
import android.net.Network

internal object ProcessNetworkBinding {
    private var scope: NetworkBindingScope<Network>? = null

    @Synchronized
    private fun scope(cm: ConnectivityManager): NetworkBindingScope<Network> =
        scope ?: NetworkBindingScope(
            read = { cm.boundNetworkForProcess },
            write = { cm.bindProcessToNetwork(it) },
        ).also { scope = it }

    fun set(cm: ConnectivityManager?, network: Network?): Boolean =
        cm?.let { scope(it).set(network) } ?: false

    fun <R> withoutBinding(cm: ConnectivityManager?, action: () -> R): R =
        if (cm == null) action() else scope(cm).withoutBinding(action)
}
