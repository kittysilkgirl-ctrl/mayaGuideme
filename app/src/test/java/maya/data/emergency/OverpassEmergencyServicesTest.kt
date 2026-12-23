package maya.data.emergency

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverpassEmergencyServicesTest {

    // Oxford centre
    private val originLat = 51.75330
    private val originLon = -1.25400

    @Test
    fun `parser selects closest police station and prefers confirmed A&E over closer non-AE hospital`() {
        val parsed = OverpassEmergencyServicesParser.parse(
            rawJson = SAMPLE_OXFORD_OVERPASS_JSON,
            originLat = originLat,
            originLon = originLon,
            searchRadiusMeters = 15_000
        )

        assertNotNull(parsed.policeStation)
        assertEquals("St Aldates Police Station", parsed.policeStation?.name)
        assertEquals("St Aldate's, Oxford, OX1 1SZ", parsed.policeStation?.address)
        assertEquals("101", parsed.policeStation?.phoneNumber)
        assertTrue((parsed.policeStation?.distanceMeters ?: 0.0) in 350.0..500.0)

        assertNotNull(parsed.accidentAndEmergency)
        assertEquals("John Radcliffe Hospital", parsed.accidentAndEmergency?.name)
        assertTrue(parsed.accidentAndEmergency?.hasConfirmedAeDepartment == true)
        assertEquals("Headley Way, Headington, Oxford, OX3 9DU", parsed.accidentAndEmergency?.address)
        assertEquals("+44 1865 741166", parsed.accidentAndEmergency?.phoneNumber)
    }

    @Test
    fun `parser falls back to nearest general hospital when no emergency=yes tag exists`() {
        val sampleJson = """
            {
              "elements": [
                {
                  "type": "way",
                  "id": 301,
                  "center": { "lat": 51.75600, "lon": -1.25000 },
                  "tags": {
                    "amenity": "hospital",
                    "name": "Community Hospital",
                    "addr:full": "12 High Street, Oxford"
                  }
                }
              ]
            }
        """.trimIndent()

        val parsed = OverpassEmergencyServicesParser.parse(sampleJson, originLat, originLon, 15_000)

        assertEquals("Community Hospital", parsed.accidentAndEmergency?.name)
        assertFalse(parsed.accidentAndEmergency?.hasConfirmedAeDepartment == true)
        assertEquals("12 High Street, Oxford", parsed.accidentAndEmergency?.address)
    }

    @Test
    fun `repository expands search radius when initial 15km query misses A&E and falls back to mirror`() =
        runBlocking {
            val requestedUrls = mutableListOf<String>()
            var callCount = 0
            val fakeClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    requestedUrls += request.url.toString()
                    callCount++
                    when (callCount) {
                        1 -> throw IOException("Simulated primary timeout")
                        2 -> jsonResponse(request, POLICE_ONLY_JSON)
                        else -> jsonResponse(request, POLICE_AND_AE_JSON)
                    }
                }
                .build()

            val repo = OverpassEmergencyServicesRepository(
                callFactory = fakeClient,
                endpoints = listOf("https://primary.test/api", "https://mirror.test/api"),
                ioDispatcher = Dispatchers.Unconfined
            )

            val result = repo.findNearestServices(originLat, originLon)

            assertTrue(result.isSuccess)
            val services = result.getOrThrow()
            assertEquals("Town Police", services.policeStation?.name)
            assertEquals("Regional A&E", services.accidentAndEmergency?.name)
            assertEquals("01234 567890", services.accidentAndEmergency?.phoneNumber)
            assertEquals(OverpassEmergencyServicesRepository.EXPANDED_RADIUS_METERS, services.searchRadiusMeters)
            assertEquals(
                listOf("https://primary.test/api", "https://mirror.test/api", "https://primary.test/api"),
                requestedUrls
            )
        }

    private fun jsonResponse(request: Request, json: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(json.toResponseBody("application/json".toMediaType()))
            .build()

    private companion object {
        val POLICE_ONLY_JSON = """
            {"elements":[
              {"type":"node","id":1,"lat":51.7501,"lon":-1.2577,
               "tags":{"amenity":"police","name":"Town Police"}}
            ]}
        """.trimIndent()

        val POLICE_AND_AE_JSON = """
            {"elements":[
              {"type":"node","id":1,"lat":51.7501,"lon":-1.2577,
               "tags":{"amenity":"police","name":"Town Police"}},
              {"type":"node","id":2,"lat":51.9000,"lon":-1.2540,
               "tags":{"amenity":"hospital","emergency":"yes","name":"Regional A&E","phone":"01234 567890"}}
            ]}
        """.trimIndent()

        val SAMPLE_OXFORD_OVERPASS_JSON = """
            {
              "elements": [
                {
                  "type": "node",
                  "id": 101,
                  "lat": 51.75010,
                  "lon": -1.25770,
                  "tags": {
                    "amenity": "police",
                    "name": "St Aldates Police Station",
                    "addr:street": "St Aldate's",
                    "addr:city": "Oxford",
                    "addr:postcode": "OX1 1SZ",
                    "phone": "101"
                  }
                },
                {
                  "type": "node",
                  "id": 102,
                  "lat": 51.77000,
                  "lon": -1.27000,
                  "tags": {
                    "amenity": "police",
                    "name": "Farther Police Post"
                  }
                },
                {
                  "type": "way",
                  "id": 201,
                  "center": { "lat": 51.75500, "lon": -1.25000 },
                  "tags": {
                    "amenity": "hospital",
                    "name": "Closer Day Clinic Hospital",
                    "emergency": "no"
                  }
                },
                {
                  "type": "way",
                  "id": 202,
                  "center": { "lat": 51.76380, "lon": -1.21980 },
                  "tags": {
                    "amenity": "hospital",
                    "emergency": "yes",
                    "name": "John Radcliffe Hospital",
                    "addr:street": "Headley Way",
                    "addr:suburb": "Headington",
                    "addr:city": "Oxford",
                    "addr:postcode": "OX3 9DU",
                    "contact:phone": "+44 1865 741166"
                  }
                }
              ]
            }
        """.trimIndent()
    }
}
