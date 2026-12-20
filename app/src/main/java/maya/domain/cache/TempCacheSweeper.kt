package maya.domain.cache

import java.io.File
import java.io.IOException

/**
 * Outcome of a cold-start temporary cache cleanup sweep.
 */
sealed interface CacheSweepResult {
    data class Success(val deletedCount: Int) : CacheSweepResult
    data class Failure(val reason: String) : CacheSweepResult
}

/**
 * Contract for sweeping leftover ephemeral capture artifacts on cold start only.
 */
interface TempCacheSweeper {
    /**
     * Sweeps leftover ephemeral capture artifacts from prior sessions without touching
     * active session files or OSMDroid map tile caches.
     *
     * Verified by:
     * - ColdStartCacheSweeperTest.`sweeps ephemeral directory and legacy temp photos while preserving osmdroid cache`
     * - ColdStartCacheSweeperTest.`second invocation in same process is a no-op to protect active captures`
     * - ColdStartCacheSweeperTest.`missing cache directory returns zero deleted count cleanly`
     */
    fun sweepColdStartCache(): CacheSweepResult
}

/**
 * Process-scoped cold-start sweeper targeting only ephemeral capture files inside app cacheDir.
 * Guards against repeated execution on Activity configuration changes so active captures are never purged.
 */
class ColdStartCacheSweeper(
    private val cacheDir: File,
    private val alreadySweptProvider: () -> Boolean = { hasSweptInProcess },
    private val markSwept: () -> Unit = { hasSweptInProcess = true }
) : TempCacheSweeper {

    /**
     * Deletes leftover files in `cacheDir/ephemeral_captures` and root-level `panic_*` /
     * `maya_capture_*` temp files exactly once per process cold start.
     * Traps [SecurityException] and [IOException] into [CacheSweepResult.Failure].
     *
     * Verified by:
     * - ColdStartCacheSweeperTest.`sweeps ephemeral directory and legacy temp photos while preserving osmdroid cache`
     * - ColdStartCacheSweeperTest.`second invocation in same process is a no-op to protect active captures`
     * - ColdStartCacheSweeperTest.`missing cache directory returns zero deleted count cleanly`
     */
    override fun sweepColdStartCache(): CacheSweepResult = if (alreadySweptProvider()) {
        CacheSweepResult.Success(deletedCount = 0)
    } else {
        performSweep()
    }

    /**
     * Executes the actual disk sweep and marks cold-start cleanup complete on success.
     *
     * Verified by:
     * - ColdStartCacheSweeperTest.`sweeps ephemeral directory and legacy temp photos while preserving osmdroid cache`
     * - ColdStartCacheSweeperTest.`missing cache directory returns zero deleted count cleanly`
     */
    private fun performSweep(): CacheSweepResult = try {
        val deleted = if (cacheDir.exists() && cacheDir.isDirectory) {
            sweepDirectoryContents()
        } else {
            0
        }
        markSwept()
        CacheSweepResult.Success(deletedCount = deleted)
    } catch (exception: SecurityException) {
        CacheSweepResult.Failure(exception.message ?: "Cache sweep security error")
    } catch (exception: IOException) {
        CacheSweepResult.Failure(exception.message ?: "Cache sweep I/O error")
    }

    /**
     * Deletes ephemeral subdirectory contents and matching legacy temp photo files.
     *
     * Verified by:
     * - ColdStartCacheSweeperTest.`sweeps ephemeral directory and legacy temp photos while preserving osmdroid cache`
     */
    private fun sweepDirectoryContents(): Int {
        val subdirDeleted = EPHEMERAL_SUBDIRECTORIES.sumOf { subdirName ->
            val dir = File(cacheDir, subdirName)
            if (dir.exists() && dir.isDirectory) {
                deleteChildrenRecursively(dir)
            } else {
                0
            }
        }
        val rootDeleted = cacheDir.listFiles { file ->
            file.isFile && EPHEMERAL_PREFIXES.any { prefix -> file.name.startsWith(prefix) }
        }.orEmpty().count { it.delete() }
        return subdirDeleted + rootDeleted
    }

    /**
     * Recursively deletes files and subdirectories inside [directory] without removing [directory] itself.
     *
     * Verified by:
     * - ColdStartCacheSweeperTest.`sweeps ephemeral directory and legacy temp photos while preserving osmdroid cache`
     */
    private fun deleteChildrenRecursively(directory: File): Int {
        var count = 0
        val children = directory.listFiles().orEmpty()
        for (child in children) {
            if (child.isDirectory) {
                count += deleteChildrenRecursively(child)
            }
            if (child.delete()) {
                count++
            }
        }
        return count
    }

    companion object {
        const val EPHEMERAL_CAPTURES_DIR = "ephemeral_captures"
        const val SHARE_TEMP_DIR = "share_temp"
        const val LEGACY_SEND_ME_DIR = "maya_send_me"
        private val EPHEMERAL_SUBDIRECTORIES = listOf(
            EPHEMERAL_CAPTURES_DIR,
            SHARE_TEMP_DIR,
            LEGACY_SEND_ME_DIR
        )
        private val EPHEMERAL_PREFIXES = listOf("panic_", "maya_capture_")

        @Volatile
        private var hasSweptInProcess: Boolean = false
    }
}
