package maya.domain.cache

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * JVM unit tests for [ColdStartCacheSweeper] mapped to
 * `app-launch-initial-state.yaml` (`launch_sequence[0]`) and `non-functional-requirements.yaml`.
 */
class ColdStartCacheSweeperTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `sweeps ephemeral directory share_temp and legacy temp photos while preserving osmdroid cache`() {
        // Given
        var swept = false
        val cacheDir = tempFolder.root
        val ephemeralDir = File(cacheDir, ColdStartCacheSweeper.EPHEMERAL_CAPTURES_DIR).apply { mkdirs() }
        val nestedPhoto = File(ephemeralDir, "rear_capture.jpg").apply { writeText("photo") }
        val shareTempDir = File(cacheDir, ColdStartCacheSweeper.SHARE_TEMP_DIR).apply { mkdirs() }
        val shareMap = File(shareTempDir, "maya_share_map_100.jpg").apply { writeText("bw-map") }
        val shareFront = File(shareTempDir, "maya_share_front_100.jpg").apply { writeText("bw-front") }
        val legacyPanic = File(cacheDir, "panic_front_123.jpg").apply { writeText("panic") }
        val legacyCapture = File(cacheDir, "maya_capture_456.jpg").apply { writeText("capture") }
        val osmTileDir = File(cacheDir, "osmdroid/tiles").apply { mkdirs() }
        val osmTile = File(osmTileDir, "tile_0_0.png").apply { writeText("tile") }

        val sweeper = ColdStartCacheSweeper(
            cacheDir = cacheDir,
            alreadySweptProvider = { swept },
            markSwept = { swept = true }
        )

        // When
        val result = sweeper.sweepColdStartCache()

        // Then
        assertEquals(CacheSweepResult.Success(deletedCount = 5), result)
        assertFalse(nestedPhoto.exists())
        assertFalse(shareMap.exists())
        assertFalse(shareFront.exists())
        assertFalse(legacyPanic.exists())
        assertFalse(legacyCapture.exists())
        assertTrue(osmTile.exists())
    }

    @Test
    fun `second invocation in same process is a no-op to protect active captures`() {
        // Given
        var swept = false
        val cacheDir = tempFolder.root
        val ephemeralDir = File(cacheDir, ColdStartCacheSweeper.EPHEMERAL_CAPTURES_DIR).apply { mkdirs() }
        File(ephemeralDir, "stale.jpg").writeText("old")
        val sweeper = ColdStartCacheSweeper(
            cacheDir = cacheDir,
            alreadySweptProvider = { swept },
            markSwept = { swept = true }
        )
        sweeper.sweepColdStartCache()

        val activeCapture = File(ephemeralDir, "active_session_photo.jpg").apply { writeText("active") }

        // When
        val secondResult = sweeper.sweepColdStartCache()

        // Then
        assertEquals(CacheSweepResult.Success(deletedCount = 0), secondResult)
        assertTrue(activeCapture.exists())
    }

    @Test
    fun `missing cache directory returns zero deleted count cleanly`() {
        // Given
        var swept = false
        val missingDir = File(tempFolder.root, "does_not_exist")
        val sweeper = ColdStartCacheSweeper(
            cacheDir = missingDir,
            alreadySweptProvider = { swept },
            markSwept = { swept = true }
        )

        // When
        val result = sweeper.sweepColdStartCache()

        // Then
        assertEquals(CacheSweepResult.Success(deletedCount = 0), result)
        assertTrue(swept)
    }
}
