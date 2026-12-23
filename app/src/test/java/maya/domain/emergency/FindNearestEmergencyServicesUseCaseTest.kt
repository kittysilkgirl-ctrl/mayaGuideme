package maya.domain.emergency

import java.io.IOException
import kotlinx.coroutines.runBlocking
import maya.domain.usecase.FindNearestEmergencyServicesUseCase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FindNearestEmergencyServicesUseCaseTest {

    @Test
    fun `returns NoLocationAvailable when coordinates are missing or out of WGS84 bounds`() =
        runBlocking {
            val useCase = FindNearestEmergencyServicesUseCase(FakeRepository(Result.success(sampleServices())))

            assertEquals(EmergencyServicesResult.NoLocationAvailable, useCase.execute(null, -1.254))
            assertEquals(EmergencyServicesResult.NoLocationAvailable, useCase.execute(51.753, null))
            assertEquals(EmergencyServicesResult.NoLocationAvailable, useCase.execute(95.0, -1.254))
            assertEquals(EmergencyServicesResult.NoLocationAvailable, useCase.execute(Double.NaN, -1.254))
        }

    @Test
    fun `returns Success with nearest police station and A&E when repository succeeds`() =
        runBlocking {
            val expected = sampleServices()
            val useCase = FindNearestEmergencyServicesUseCase(FakeRepository(Result.success(expected)))

            val result = useCase.execute(51.7533, -1.2540)

            assertTrue(result is EmergencyServicesResult.Success)
            val loaded = (result as EmergencyServicesResult.Success).services
            assertEquals("St Aldates Police Station", loaded.policeStation?.name)
            assertEquals("John Radcliffe Hospital A&E", loaded.accidentAndEmergency?.name)
            assertEquals("+44 1865 741166", loaded.accidentAndEmergency?.phoneNumber)
        }

    @Test
    fun `maps repository failure to calm Unavailable result`() = runBlocking {
        val useCase = FindNearestEmergencyServicesUseCase(
            FakeRepository(Result.failure(IOException("Network offline")))
        )

        val result = useCase.execute(51.7533, -1.2540)

        assertEquals(EmergencyServicesResult.Unavailable("Network offline"), result)
    }

    @Test
    fun `EmergencyDistanceFormatter formats sub-kilometer distances in meters and longer in km`() {
        assertEquals("0 m", EmergencyDistanceFormatter.formatDistance(-5.0))
        assertEquals("345 m", EmergencyDistanceFormatter.formatDistance(344.6))
        assertEquals("999 m", EmergencyDistanceFormatter.formatDistance(999.0))
        assertEquals("1.0 km", EmergencyDistanceFormatter.formatDistance(1_000.0))
        assertEquals("2.4 km", EmergencyDistanceFormatter.formatDistance(2_380.0))
    }

    private fun sampleServices(): NearbyEmergencyServices = NearbyEmergencyServices(
        policeStation = EmergencyServicePlace(
            id = "node/1",
            type = EmergencyServiceType.POLICE,
            name = "St Aldates Police Station",
            latitude = 51.7501,
            longitude = -1.2577,
            distanceMeters = 435.0,
            address = "St Aldate's, Oxford OX1 1SZ",
            phoneNumber = "101"
        ),
        accidentAndEmergency = EmergencyServicePlace(
            id = "way/2",
            type = EmergencyServiceType.ACCIDENT_AND_EMERGENCY,
            name = "John Radcliffe Hospital A&E",
            latitude = 51.7638,
            longitude = -1.2198,
            distanceMeters = 2_630.0,
            address = "Headley Way, Headington, Oxford OX3 9DU",
            phoneNumber = "+44 1865 741166",
            hasConfirmedAeDepartment = true
        ),
        searchRadiusMeters = 15_000
    )

    private class FakeRepository(
        private val response: Result<NearbyEmergencyServices>
    ) : EmergencyServicesRepository {
        override suspend fun findNearestServices(
            latitude: Double,
            longitude: Double
        ): Result<NearbyEmergencyServices> = response
    }
}
