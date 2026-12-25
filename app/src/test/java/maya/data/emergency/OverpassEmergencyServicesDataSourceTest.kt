package maya.data.emergency

import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import maya.domain.emergency.EmergencyDelayProvider
import maya.domain.emergency.EmergencyFetchOutcome
import maya.domain.emergency.EmergencyLookupFailure
import maya.domain.logging.GuidanceDiagnosticsLogger
import maya.domain.model.GuidanceError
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
 * 1:1 BDD unit tests for [OverpassEmergencyServicesDataSource] covering `DEC-013` Scenarios 1, 2,
 * and 7 plus `DEC-015` Overpass stall fixes (`[out:json][timeout:15][maxsize:16777216]`,
 * `out center;`, HTTP status + JSON `remark` logging/failover, exponential backoff, and in-flight
 * request deduplication).
 */
class OverpassEmergencyServicesDataSourceTest {

    // Travelodge Oxford Peartree live test coordinates from DEC-013 / Spec DEC-007
    private val originLat = 51.79477
    private val originLon = -1.28262

    @Test
    fun `Scenario 1 - nwr query attaches User-Agent, timeout 15, maxsize 16MB, out center, and expands 8km to 20km`() =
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

            // Verify explicit User-Agent on every outbound call
            assertTrue(capturedUserAgents.isNotEmpty())
            assertTrue(capturedUserAgents.all { it == OverpassEmergencyServicesDataSource.USER_AGENT_VALUE })

            // Verify [out:json][timeout:15][maxsize:16777216], nwr, out center;, and 8000 -> 20000 progression
            assertEquals(2, capturedBodies.size)
            val decodedFirst = java.net.URLDecoder.decode(capturedBodies[0], "UTF-8")
            val decodedSecond = java.net.URLDecoder.decode(capturedBodies[1], "UTF-8")
            assertTrue(decodedFirst.contains("[out:json][timeout:15][maxsize:16777216]"))
            assertTrue(decodedFirst.contains("nwr") && decodedFirst.contains("around:8000"))
            assertTrue(decodedFirst.endsWith("out center;"))
            assertTrue(decodedSecond.contains("around:20000"))
        }

    @Test
    fun `Scenario 2 - HTTP 429 and timeout trigger exponential backoff and sequential failover across mirror pool`() =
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
                            throw SocketTimeoutException("Simulated hotel Wi-Fi read timeout")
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
            assertEquals(listOf(400L, 800L), recordedBackoffs)
        }

    @Test
    fun `DEC-015 - HTTP 200 Overpass JSON remark timeout logs status and remark and fails over to secondary mirror`() =
        runBlocking {
            val loggedStages = mutableListOf<Pair<String, String>>()
            val diagnostics = object : GuidanceDiagnosticsLogger {
                override fun logStage(stage: String, detail: String) {
                    loggedStages += stage to detail
                }

                override fun logFailure(stage: String, error: GuidanceError) = Unit
            }
            val requestedUrls = mutableListOf<String>()

            val fakeClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    val url = request.url.toString()
                    requestedUrls += url
                    if (url == OverpassEmergencyServicesDataSource.DEFAULT_MIRRORS[0]) {
                        val timeoutRemark =
                            "runtime error: Query timed out in around at line 1 after 16 seconds."
                        jsonResponse(
                            request,
                            200,
                            """{"version":0.6,"remark":"$timeoutRemark","elements":[]}"""
                        )
                    } else {
                        jsonResponse(request, 200, POLICE_RELATION_AND_AE_WAY_JSON)
                    }
                }
                .build()

            val dataSource = OverpassEmergencyServicesDataSource(
                callFactory = fakeClient,
                delayProvider = EmergencyDelayProvider { },
                diagnosticsLogger = diagnostics,
                ioDispatcher = Dispatchers.Unconfined
            )

            val outcome = dataSource.fetchNearby(originLat, originLon)

            assertTrue(outcome is EmergencyFetchOutcome.Success)
            assertEquals(OverpassEmergencyServicesDataSource.DEFAULT_MIRRORS.take(2), requestedUrls)
            assertTrue(loggedStages.any { it.first == "overpass_emergency_http" && it.second.contains("status=200") })
            assertTrue(
                loggedStages.any {
                    it.first == "overpass_emergency_remark" &&
                        it.second.contains("status=200") &&
                        it.second.contains("Query timed out")
                }
            )
        }

    @Test
    fun `DEC-015 - concurrent requests for same spatial cell deduplicate into a single Overpass network call`() =
        runBlocking {
            val networkHits = AtomicInteger(0)
            val firstHitEntered = CountDownLatch(1)
            val releaseGate = CountDownLatch(1)

            val fakeClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    networkHits.incrementAndGet()
                    firstHitEntered.countDown()
                    releaseGate.await(3, TimeUnit.SECONDS)
                    jsonResponse(chain.request(), 200, POLICE_RELATION_AND_AE_WAY_JSON)
                }
                .build()

            val dataSource = OverpassEmergencyServicesDataSource(
                callFactory = fakeClient,
                config = OverpassDataSourceConfig(endpoints = listOf("https://mirror1.test/api")),
                delayProvider = EmergencyDelayProvider { },
                ioDispatcher = Dispatchers.IO
            )

            val call1 = async(Dispatchers.Default) { dataSource.fetchNearby(originLat, originLon) }
            assertTrue(firstHitEntered.await(2, TimeUnit.SECONDS))
            val call2 = async(Dispatchers.Default) { dataSource.fetchNearby(originLat + 0.0002, originLon - 0.0002) }
            val call3 = async(Dispatchers.Default) { dataSource.fetchNearby(originLat, originLon) }
            Thread.sleep(60)
            releaseGate.countDown()

            val results = awaitAll(call1, call2, call3)
            assertEquals(1, networkHits.get())
            assertTrue(results.all { it is EmergencyFetchOutcome.Success })
        }

    @Test
    fun `Scenario 2 - wall-clock budget cap stops mirror loop cleanly when budget is exhausted`() =
        runBlocking {
            var nowMs = 1_000_000L
            val clock = QuotaClock { nowMs }
            val requestedUrls = mutableListOf<String>()

            val fakeClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    requestedUrls += chain.request().url.toString()
                    nowMs += OverpassEmergencyServicesDataSource.TOTAL_BUDGET_MS + 1_000L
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
