package maya.data.emergency

import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import maya.domain.emergency.EmergencyDelayProvider
import maya.domain.emergency.EmergencyFetchOutcome
import maya.domain.emergency.EmergencyLookupFailure
import maya.domain.time.QuotaClock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1:1 BDD unit tests for [OverpassEmergencyServicesDataSource] covering
 * `emergency-services-overlay-resilience-and-caching.yaml` Scenarios 1, 2, and 7.
 */
class OverpassEmergencyServicesDataSourceTest {

    // Travelodge Oxford Peartree live test coordinates from DEC-013 / Spec DEC-007
    private val originLat = 51.79477
    private val originLon = -1.28262

    @Test
    fun `Scenario 1 - nwr query attaches MayaGuideMe User-Agent and expands 10km to 20km when category missing`() =
        runBlocking {
            val capturedUserAgents = mutableListOf<String?>()
            val capturedBodies = mutableListOf<String>()
            var callCount = 0

            val fakeClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    capturedUserAgents += request.header("User-Agent")
                    capturedBodies += readBody(request)
                    callCount++
                    if (callCount == 1) {
                        jsonResponse(request, 200, AE_ONLY_JSON)
                    } else {
                        jsonResponse(request, 200, POLICE_RELATION_AND_AE_WAY_JSON)
                    }
                }
                .build()

            val dataSource = OverpassEmergencyServicesDataSource(
                callFactory = fakeClient,
                config = OverpassDataSourceConfig(
                    endpoints = listOf("https://mirror1.test/api/interpreter"),
                    backoffMs = 400L
                ),
                delayProvider = EmergencyDelayProvider { },
                ioDispatcher = Dispatchers.Unconfined
            )

            val outcome = dataSource.fetchNearby(originLat, originLon)

            assertTrue(outcome is EmergencyFetchOutcome.Success)
            val services = (outcome as EmergencyFetchOutcome.Success).services
            assertEquals(OverpassEmergencyServicesDataSource.EXPANDED_RADIUS_METERS, services.searchRadiusMeters)
            assertEquals("Kidlington Police Station", services.policeStation?.name)
            assertEquals("John Radcliffe Hospital", services.accidentAndEmergency?.name)
            assertTrue(services.accidentAndEmergency?.hasConfirmedAeDepartment == true)

            // Verify User-Agent contract on every outbound call
            assertTrue(capturedUserAgents.isNotEmpty())
            assertTrue(capturedUserAgents.all { it == OverpassEmergencyServicesDataSource.USER_AGENT_VALUE })

            // Verify nwr + out center tags + 10000 -> 20000 radius progression
            assertEquals(2, capturedBodies.size)
            assertTrue(capturedBodies[0].contains("nwr") && capturedBodies[0].contains("10000"))
            assertTrue(
                capturedBodies[0].contains("out+center+tags") ||
                    capturedBodies[0].contains("out%20center%20tags")
            )
            assertTrue(capturedBodies[1].contains("20000"))
        }

    @Test
    fun `Scenario 2 - HTTP 429 and timeout trigger 400ms backoff and sequential failover across mirror pool`() =
        runBlocking {
            val requestedUrls = mutableListOf<String>()
            val recordedBackoffs = mutableListOf<Long>()

            val fakeClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    val url = request.url.toString()
                    requestedUrls += url
                    when (url) {
                        OverpassEmergencyServicesDataSource.DEFAULT_MIRRORS[0] ->
                            jsonResponse(request, 429, "Too Many Requests")
                        OverpassEmergencyServicesDataSource.DEFAULT_MIRRORS[1] ->
                            throw SocketTimeoutException("Simulated 6s hotel Wi-Fi read timeout")
                        else ->
                            jsonResponse(request, 200, POLICE_RELATION_AND_AE_WAY_JSON)
                    }
                }
                .build()

            val dataSource = OverpassEmergencyServicesDataSource(
                callFactory = fakeClient,
                delayProvider = EmergencyDelayProvider { millis -> recordedBackoffs += millis },
                ioDispatcher = Dispatchers.Unconfined
            )

            val outcome = dataSource.fetchNearby(originLat, originLon)

            assertTrue(outcome is EmergencyFetchOutcome.Success)
            val services = (outcome as EmergencyFetchOutcome.Success).services
            assertNotNull(services.policeStation)
            assertNotNull(services.accidentAndEmergency)
            assertEquals(OverpassEmergencyServicesDataSource.DEFAULT_MIRRORS, requestedUrls)
            assertEquals(listOf(400L, 400L), recordedBackoffs)
        }

    @Test
    fun `Scenario 2 - wall-clock budget cap stops mirror loop cleanly within 18 seconds`() =
        runBlocking {
            var nowMs = 1_000_000L
            val clock = QuotaClock { nowMs }
            val requestedUrls = mutableListOf<String>()

            val fakeClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    requestedUrls += chain.request().url.toString()
                    nowMs += 19_000L // Simulate exhausting entire 18s budget on first mirror
                    throw SocketTimeoutException("Slow hotel Wi-Fi")
                }
                .build()

            val dataSource = OverpassEmergencyServicesDataSource(
                callFactory = fakeClient,
                clock = clock,
                delayProvider = EmergencyDelayProvider { nowMs += it },
                ioDispatcher = Dispatchers.Unconfined
            )

            val outcome = dataSource.fetchNearby(originLat, originLon)

            assertTrue(outcome is EmergencyFetchOutcome.Failure)
            assertTrue((outcome as EmergencyFetchOutcome.Failure).failure is EmergencyLookupFailure.NetworkTimeout)
            assertEquals(1, requestedUrls.size)
        }

    @Test
    fun `Scenario 7 - skips malformed OSM elements without poisoning valid Police and A&E results`() =
        runBlocking {
            val mixedPayload = """
                {
                  "elements": [
                    {
                      "type": "way",
                      "id": 999,
                      "tags": {
                        "amenity": "police",
                        "name": "Malformed Missing Coordinates Police"
                      }
                    },
                    {
                      "type": "node",
                      "id": 1001,
                      "lat": 51.7501,
                      "lon": -1.2577,
                      "tags": {
                        "amenity": "police",
                        "name": "St Aldates Police Station",
                        "phone": "101"
                      }
                    },
                    {
                      "type": "way",
                      "id": 1002,
                      "center": { "lat": 51.7638, "lon": -1.2198 },
                      "tags": {
                        "amenity": "hospital",
                        "emergency": "yes",
                        "name": "John Radcliffe Hospital",
                        "contact:phone": "+44 1865 741166"
                      }
                    }
                  ]
                }
            """.trimIndent()

            val fakeClient = OkHttpClient.Builder()
                .addInterceptor { chain -> jsonResponse(chain.request(), 200, mixedPayload) }
                .build()

            val dataSource = OverpassEmergencyServicesDataSource(
                callFactory = fakeClient,
                config = OverpassDataSourceConfig(endpoints = listOf("https://mirror.test/api")),
                delayProvider = EmergencyDelayProvider { },
                ioDispatcher = Dispatchers.Unconfined
            )

            val outcome = dataSource.fetchNearby(originLat, originLon)

            assertTrue(outcome is EmergencyFetchOutcome.Success)
            val services = (outcome as EmergencyFetchOutcome.Success).services
            assertEquals("St Aldates Police Station", services.policeStation?.name)
            assertEquals("John Radcliffe Hospital", services.accidentAndEmergency?.name)
        }

    @Test
    fun `Scenario 7 - root JSON syntax or schema corruption maps distinctly to ParseFailure`() =
        runBlocking {
            val fakeClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    jsonResponse(chain.request(), 200, "<html>502 Bad Gateway</html>")
                }
                .build()

            val dataSource = OverpassEmergencyServicesDataSource(
                callFactory = fakeClient,
                config = OverpassDataSourceConfig(endpoints = listOf("https://mirror.test/api")),
                delayProvider = EmergencyDelayProvider { },
                ioDispatcher = Dispatchers.Unconfined
            )

            val outcome = dataSource.fetchNearby(originLat, originLon)

            assertTrue(outcome is EmergencyFetchOutcome.Failure)
            assertTrue((outcome as EmergencyFetchOutcome.Failure).failure is EmergencyLookupFailure.ParseFailure)
        }

    @Test(expected = CancellationException::class)
    fun `Cancellation hygiene - CancellationException propagates immediately without retry`() {
        runBlocking {
            val fakeClient = OkHttpClient.Builder()
                .addInterceptor { chain -> jsonResponse(chain.request(), 429, "Rate limited") }
                .build()

            val dataSource = OverpassEmergencyServicesDataSource(
                callFactory = fakeClient,
                delayProvider = EmergencyDelayProvider { throw CancellationException("Cancelled by caller") },
                ioDispatcher = Dispatchers.Unconfined
            )

            dataSource.fetchNearby(originLat, originLon)
        }
    }

    private fun readBody(request: Request): String {
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        return buffer.readUtf8()
    }

    private fun jsonResponse(request: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    private companion object {
        val AE_ONLY_JSON = """
            {
              "elements": [
                {
                  "type": "way",
                  "id": 202,
                  "center": { "lat": 51.7638, "lon": -1.2198 },
                  "tags": {
                    "amenity": "hospital",
                    "emergency": "yes",
                    "name": "John Radcliffe Hospital",
                    "phone": "+44 1865 741166"
                  }
                }
              ]
            }
        """.trimIndent()

        val POLICE_RELATION_AND_AE_WAY_JSON = """
            {
              "elements": [
                {
                  "type": "relation",
                  "id": 501,
                  "center": { "lat": 51.8230, "lon": -1.2925 },
                  "tags": {
                    "amenity": "police",
                    "name": "Kidlington Police Station",
                    "addr:street": "Oxford Road",
                    "addr:city": "Kidlington",
                    "phone": "101"
                  }
                },
                {
                  "type": "way",
                  "id": 202,
                  "center": { "lat": 51.7638, "lon": -1.2198 },
                  "tags": {
                    "amenity": "hospital",
                    "healthcare:speciality": "emergency",
                    "name": "John Radcliffe Hospital",
                    "addr:street": "Headley Way",
                    "addr:city": "Oxford",
                    "contact:phone": "+44 1865 741166"
                  }
                }
              ]
            }
        """.trimIndent()
    }
}
