package maya.data.network

import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/**
 * Timeout profile (in seconds) for deriving a scoped [OkHttpClient] from a shared base client.
 */
data class HttpClientTimeouts(
    val connectSeconds: Long,
    val readSeconds: Long,
    val writeSeconds: Long? = null,
    val callSeconds: Long? = null
)

/**
 * DRY factory for deriving per-service [OkHttpClient] instances from a single shared base client
 * via [OkHttpClient.newBuilder], reusing one underlying connection pool and thread dispatcher
 * across `maya-spatial-edge`, Overpass, OSRM/Valhalla, Nominatim/Wikidata, and what3words.
 */
object HttpClientFactory {

    val sharedBaseClient: OkHttpClient by lazy { OkHttpClient() }

    fun derive(
        timeouts: HttpClientTimeouts,
        baseClient: OkHttpClient = sharedBaseClient
    ): OkHttpClient = baseClient.newBuilder()
        .connectTimeout(timeouts.connectSeconds, TimeUnit.SECONDS)
        .readTimeout(timeouts.readSeconds, TimeUnit.SECONDS)
        .apply {
            timeouts.writeSeconds?.let { writeTimeout(it, TimeUnit.SECONDS) }
            timeouts.callSeconds?.let { callTimeout(it, TimeUnit.SECONDS) }
        }
        .build()
}
