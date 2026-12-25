package maya.data.emergency

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServiceType
import maya.domain.emergency.EmergencyTravelMode
import maya.domain.location.NetworkConnectivityProvider
import okio.Buffer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for web-gated A&E/Police detail enrichment ([WebEmergencyPlaceDetailsEnricher])
 * and zero-API-key OSRM routing with offline direct-line fallback ([OsrmEmergencyRouteRepository]).
 */
class WebEmergencyPlaceDetailsAndRouteTest {

    private val aeMissingDetails = EmergencyServicePlace(
        id = "node/901",
        type = EmergencyServiceType.ACCIDENT_AND_EMERGENCY,
        name = "John Radcliffe Hospital A&E",
        latitude = 51.7638,
        longitude = -1.2198,
        distanceMeters = 5_400.0,
        address = null,
        phoneNumber = null,
        hasConfirmedAeDepartment = true
    )

    private val policeMissingDetails = EmergencyServicePlace(
        id = "node/902",
        type = EmergencyServiceType.POLICE,
        name = "Kidlington Police Station",
        latitude = 51.8230,
        longitude = -1.2925,
        distanceMeters = 3_210.0,
        address = null,
        phoneNumber = null
    )

    @Test
    fun `enricher skips all network requests when device is offline`() = runBlocking {
        var calls = 0
        val enricher = WebEmergencyPlaceDetailsEnricher(
            networkConnectivityProvider = connectivity(online = false),
            callFactory = fakeClient {
                calls++
                error("Should not hit network while offline")
            },
            ioDispatcher = Dispatchers.Unconfined
        )

        val result = enricher.enrichIfNeeded(aeMissingDetails)

        assertEquals(0, calls)
        assertNull(result.address)
        assertNull(result.phoneNumber)
    }

    @Test
    fun `enricher resolves A&E address via Nominatim and switchboard via campus Overpass ignoring 999`() =
        runBlocking {
            val client = fakeClient { request ->
                val url = request.url.toString()
                when {
                    url.contains("nominatim") -> jsonResponse(
                        request,
                        """
                        {
                          "address": {
                            "road": "Headley Way",
                            "suburb": "Headington",
                            "city": "Oxford",
                            "postcode": "OX3 9DU",
                            "country_code": "gb"
                          },
                          "extratags": {
                            "phone": "999"
                          }
                        }
                        """.trimIndent()
                    )
                    url.contains("overpass") -> jsonResponse(
                        request,
                        """
                        {
                          "elements": [
                            {
                              "tags": {
                                "amenity": "hospital",
                                "phone": "+44 1865 741166"
                              }
                            }
                          ]
                        }
                        """.trimIndent()
                    )
                    else -> error("Unexpected URL: $url")
                }
            }
            val enricher = WebEmergencyPlaceDetailsEnricher(
                networkConnectivityProvider = connectivity(online = true),
                callFactory = client,
                ioDispatcher = Dispatchers.Unconfined
            )

            val enriched = enricher.enrichIfNeeded(aeMissingDetails)

            assertEquals("Headley Way, Headington, Oxford, OX3 9DU", enriched.address)
            assertEquals("+44 1865 741166", enriched.phoneNumber)
            assertEquals(
                WebEmergencyPlaceDetailsEnricher.LABEL_HOSPITAL_SWITCHBOARD,
                enriched.phoneLabel
            )
        }

    @Test
    fun `enricher resolves switchboard phone via Wikidata P1329 when OSM tags omit phone`() =
        runBlocking {
            val client = fakeClient { request ->
                val url = request.url.toString()
                when {
                    url.contains("nominatim") -> jsonResponse(
                        request,
                        """
                        {
                          "address": {
                            "road": "Headley Way",
                            "city": "Oxford",
                            "postcode": "OX3 9DU",
                            "country_code": "gb"
                          },
                          "extratags": {
                            "wikidata": "Q6254107"
                          }
                        }
                        """.trimIndent()
                    )
                    url.contains("overpass") -> jsonResponse(request, """{"elements": []}""")
                    url.contains("Q6254107.json") -> jsonResponse(
                        request,
                        """
                        {
                          "entities": {
                            "Q6254107": {
                              "claims": {
                                "P1329": [
                                  {
                                    "mainsnak": {
                                      "datavalue": { "value": "+44-1865-741166" }
                                    }
                                  }
                                ]
                              }
                            }
                          }
                        }
                        """.trimIndent()
                    )
                    else -> error("Unexpected URL: $url")
                }
            }
            val enricher = WebEmergencyPlaceDetailsEnricher(
                networkConnectivityProvider = connectivity(online = true),
                callFactory = client,
                ioDispatcher = Dispatchers.Unconfined
            )

            val enriched = enricher.enrichIfNeeded(aeMissingDetails)

            assertEquals("Headley Way, Oxford, OX3 9DU", enriched.address)
            assertEquals("+44-1865-741166", enriched.phoneNumber)
            assertEquals(
                WebEmergencyPlaceDetailsEnricher.LABEL_HOSPITAL_SWITCHBOARD,
                enriched.phoneLabel
            )
        }

    @Test
    fun `enricher falls back honestly to UK 111 for A&E and 101 for Police when switchboard unlisted`() =
        runBlocking {
            val client = fakeClient { request ->
                val url = request.url.toString()
                when {
                    url.contains("nominatim") -> jsonResponse(
                        request,
                        """
                        {
                          "address": {
                            "road": "Oxford Road",
                            "town": "Kidlington",
                            "postcode": "OX5 2NX",
                            "country_code": "gb"
                          }
                        }
                        """.trimIndent()
                    )
                    else -> jsonResponse(request, """{"elements": []}""")
                }
            }
            val enricher = WebEmergencyPlaceDetailsEnricher(
                networkConnectivityProvider = connectivity(online = true),
                callFactory = client,
                ioDispatcher = Dispatchers.Unconfined
            )

            val enrichedAe = enricher.enrichIfNeeded(aeMissingDetails)
            val enrichedPolice = enricher.enrichIfNeeded(policeMissingDetails)

            assertEquals("111", enrichedAe.phoneNumber)
            assertEquals(WebEmergencyPlaceDetailsEnricher.LABEL_UK_NHS_111, enrichedAe.phoneLabel)
            assertEquals("101", enrichedPolice.phoneNumber)
            assertEquals(WebEmergencyPlaceDetailsEnricher.LABEL_UK_POLICE_101, enrichedPolice.phoneLabel)
        }

    @Test
    fun `route repository returns offline direct-line fallback with compass bearing when offline`() =
        runBlocking {
            var calls = 0
            val repo = OsrmEmergencyRouteRepository(
                networkConnectivityProvider = connectivity(online = false),
                callFactory = fakeClient {
                    calls++
                    error("Should not call routing servers offline")
                },
                ioDispatcher = Dispatchers.Unconfined
            )

            val route = repo.buildRoute(51.79477, -1.28262, aeMissingDetails)

            assertEquals(0, calls)
            assertTrue(route.isOfflineDirectLine)
            assertEquals(2, route.waypoints.size)
            assertEquals(51.79477, route.waypoints.first().latitude, 1e-6)
            assertEquals(aeMissingDetails.latitude, route.waypoints.last().latitude, 1e-6)
            assertEquals("SE", route.cardinalDirection)
            assertTrue((route.bearingDegrees ?: -1.0) in 120.0..150.0)
            assertTrue(route.formatSummary().contains("SE"))
            assertTrue(route.formatSummary().contains("direct line (offline)"))
        }

    @Test
    fun `route repository prefers Valhalla pedestrian route and supports Bus Transit multimodal toggle`() =
        runBlocking {
            val capturedBodies = mutableListOf<String>()
            // Encoded precision-6 polyline for (51.79477,-1.28262) -> (51.76380,-1.21980)
            val encodedShape = encodePolyline6(
                listOf(
                    51.79477 to -1.28262,
                    51.77800 to -1.25100,
                    51.76380 to -1.21980
                )
            )
            val client = fakeClient { request ->
                val buffer = Buffer()
                request.body?.writeTo(buffer)
                capturedBodies += buffer.readUtf8()
                jsonResponse(
                    request,
                    """
                    {
                      "trip": {
                        "summary": { "length": 6.12, "time": 4200.0 },
                        "legs": [ { "shape": "$encodedShape" } ]
                      }
                    }
                    """.trimIndent()
                )
            }
            val repo = OsrmEmergencyRouteRepository(
                networkConnectivityProvider = connectivity(online = true),
                callFactory = client,
                ioDispatcher = Dispatchers.Unconfined
            )

            val walkRoute = repo.buildRoute(51.79477, -1.28262, aeMissingDetails, EmergencyTravelMode.PEDESTRIAN)
            assertFalse(walkRoute.isOfflineDirectLine)
            assertEquals(OsrmEmergencyRouteRepository.PROVIDER_VALHALLA, walkRoute.routingProvider)
            assertEquals(EmergencyTravelMode.PEDESTRIAN, walkRoute.travelMode)
            assertEquals(3, walkRoute.waypoints.size)
            assertEquals(51.77800, walkRoute.waypoints[1].latitude, 1e-4)
            assertEquals(6120.0, walkRoute.distanceMeters, 1.0)
            assertTrue(walkRoute.formatSummary().contains("Walk"))
            assertTrue(capturedBodies[0].contains("\"costing\":\"pedestrian\""))

            val transitRoute = repo.buildRoute(51.79477, -1.28262, aeMissingDetails, EmergencyTravelMode.TRANSIT)
            assertEquals(EmergencyTravelMode.TRANSIT, transitRoute.travelMode)
            assertTrue(transitRoute.formatSummary().contains("Bus/Transit"))
            assertTrue(capturedBodies[1].contains("\"costing\":\"multimodal\""))
        }

    @Test
    fun `route repository falls back to OSRM pedestrian GeoJSON when Valhalla fails`() =
        runBlocking {
            val requestedUrls = mutableListOf<String>()
            val client = fakeClient { request ->
                val url = request.url.toString()
                requestedUrls += url
                if (url.contains("valhalla")) {
                    throw IOException("Valhalla unreachable")
                } else {
                    jsonResponse(
                        request,
                        """
                        {
                          "code": "Ok",
                          "routes": [
                            {
                              "distance": 6240.5,
                              "duration": 720.0,
                              "geometry": {
                                "type": "LineString",
                                "coordinates": [
                                  [-1.28262, 51.79477],
                                  [-1.25100, 51.77800],
                                  [-1.21980, 51.76380]
                                ]
                              }
                            }
                          ]
                        }
                        """.trimIndent()
                    )
                }
            }
            val repo = OsrmEmergencyRouteRepository(
                networkConnectivityProvider = connectivity(online = true),
                callFactory = client,
                ioDispatcher = Dispatchers.Unconfined
            )

            val route = repo.buildRoute(51.79477, -1.28262, aeMissingDetails)

            assertFalse(route.isOfflineDirectLine)
            assertEquals(OsrmEmergencyRouteRepository.PROVIDER_OSRM_PEDESTRIAN, route.routingProvider)
            assertTrue(requestedUrls.any { it.contains("valhalla") })
            assertTrue(requestedUrls.any { it.contains("routed-foot/route/v1/foot") })
            assertEquals(3, route.waypoints.size)
            assertEquals(51.77800, route.waypoints[1].latitude, 1e-6)
            assertEquals(-1.25100, route.waypoints[1].longitude, 1e-6)
            assertEquals(6240.5, route.distanceMeters, 0.1)
            assertEquals(720, route.durationSeconds)
            assertTrue(route.formatSummary().contains("~12 min"))
        }

    @Test
    fun `route repository falls back to direct line on OSRM IOException`() = runBlocking {
        val repo = OsrmEmergencyRouteRepository(
            networkConnectivityProvider = connectivity(online = true),
            callFactory = fakeClient { throw IOException("timeout") },
            ioDispatcher = Dispatchers.Unconfined
        )

        val route = repo.buildRoute(51.79477, -1.28262, policeMissingDetails)

        assertTrue(route.isOfflineDirectLine)
        assertEquals(2, route.waypoints.size)
        assertEquals(policeMissingDetails.id, route.destination.id)
    }

    private fun connectivity(online: Boolean): NetworkConnectivityProvider =
        object : NetworkConnectivityProvider {
            override fun isOnline(): Boolean = online
        }

    private fun fakeClient(responder: (Request) -> Response): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain -> responder(chain.request()) }
            .build()

    private fun jsonResponse(request: Request, body: String): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    private fun encodePolyline6(points: List<Pair<Double, Double>>): String {
        val sb = StringBuilder()
        var prevLat = 0
        var prevLon = 0
        for ((lat, lon) in points) {
            val latE6 = Math.round(lat * 1_000_000.0).toInt()
            val lonE6 = Math.round(lon * 1_000_000.0).toInt()
            encodeSigned(latE6 - prevLat, sb)
            encodeSigned(lonE6 - prevLon, sb)
            prevLat = latE6
            prevLon = lonE6
        }
        return sb.toString()
    }

    private fun encodeSigned(value: Int, sb: StringBuilder) {
        var v = if (value < 0) (value shl 1).inv() else (value shl 1)
        while (v >= 0x20) {
            sb.append(((0x20 or (v and 0x1f)) + 63).toChar())
            v = v ushr 5
        }
        sb.append((v + 63).toChar())
    }
}
