package maya.data.location

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import maya.domain.emergency.NetworkTransitionObserver

/**
 * Android [ConnectivityManager] adapter emitting validated network transport transitions
 * (e.g., `"WIFI"` -> `"CELLULAR"`) so the Police & A&E overlay can auto-refresh when leaving
 * rate-limited shared Wi-Fi for 5G/mobile data (`DEC-013` / Spec `DEC-007` Scenario 6).
 */
class AndroidNetworkTransitionObserver(
    context: Context
) : NetworkTransitionObserver {

    private val connectivityManager: ConnectivityManager? =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    override fun validatedNetworkTransitions(): Flow<String> = callbackFlow {
        val manager = connectivityManager
        if (manager == null) {
            close()
            return@callbackFlow
        }

        val callback = createTransitionCallback { transport -> trySend(transport) }
        val registered = registerDefaultCallbackSafely(manager, callback)

        awaitClose {
            if (registered) {
                unregisterCallbackSafely(manager, callback)
            }
        }
    }

    private fun createTransitionCallback(
        onTransition: (String) -> Unit
    ): ConnectivityManager.NetworkCallback = object : ConnectivityManager.NetworkCallback() {
        private var lastValidatedSignature: String? = null

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities
        ) {
            val isValidated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (!isValidated) return
            val transport = classifyTransport(networkCapabilities)
            val signature = "${network.networkHandle}:$transport"
            if (lastValidatedSignature != null && lastValidatedSignature != signature) {
                onTransition(transport)
            }
            lastValidatedSignature = signature
        }
    }

    private fun registerDefaultCallbackSafely(
        manager: ConnectivityManager,
        callback: ConnectivityManager.NetworkCallback
    ): Boolean = try {
        manager.registerDefaultNetworkCallback(callback)
        true
    } catch (_: SecurityException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }

    private fun unregisterCallbackSafely(
        manager: ConnectivityManager,
        callback: ConnectivityManager.NetworkCallback
    ) {
        try {
            manager.unregisterNetworkCallback(callback)
        } catch (_: IllegalArgumentException) {
            // Already unregistered by system.
        }
    }

    private fun classifyTransport(caps: NetworkCapabilities): String = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
        else -> "OTHER"
    }
}
