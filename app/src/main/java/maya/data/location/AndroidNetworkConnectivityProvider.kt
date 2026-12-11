package maya.data.location

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import maya.domain.location.NetworkConnectivityProvider

/**
 * Lightweight network transport probe for offline map/guidance UX awareness and
 * `maya-spatial-edge` `network_link.transport_type` telemetry.
 */
class AndroidNetworkConnectivityProvider(
    context: Context
) : NetworkConnectivityProvider {

    private val connectivityManager: ConnectivityManager? =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    /**
     * Returns true when an active network offers internet capability.
     * Traps [SecurityException] safely and reports offline rather than crashing.
     *
     * Hardware/UI-verified on Pixel 8 Pro.
     */
    override fun isOnline(): Boolean = activeCapabilities()
        ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

    /**
     * Identifies the primary active network transport (`"WIFI"`, `"CELLULAR"`, `"ETHERNET"`, `"OFFLINE"`).
     *
     * Hardware/UI-verified on Pixel 8 Pro.
     */
    override fun currentTransportType(): String {
        val caps = activeCapabilities()
        return when {
            caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> "OFFLINE"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
            else -> "OTHER"
        }
    }

    private fun activeCapabilities(): NetworkCapabilities? = try {
        val manager = connectivityManager
        val activeNetwork = manager?.activeNetwork
        activeNetwork?.let { manager.getNetworkCapabilities(it) }
    } catch (_: SecurityException) {
        null
    }
}
