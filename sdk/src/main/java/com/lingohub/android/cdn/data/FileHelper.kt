package com.lingohub.android.cdn.data

import com.lingohub.android.cdn.data.model.Bundle
import com.lingohub.android.cdn.data.model.Item
import com.lingohub.android.cdn.utils.LingoHubLogger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.DecodeSequenceMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeToSequence
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipFile


internal interface IFileHelper {
    /**
     * Writes the archive of a release to a file of its own while it is downloaded, and closes [download]. Unlike
     * everything else here, it takes as long as the network does, and can run while the live bundle is read or
     * replaced.
     */
    suspend fun saveArchive(download: InputStream): File

    /** Extracts and validates [archive] next to the live bundle, for [activateStagedBundle], and deletes it. */
    suspend fun stageBundle(archive: File)

    /**
     * Makes the staged bundle the live one and keeps the replaced one as the previous bundle. Blocking, but
     * brief: a few renames, and removing the live bundle if it could never be read.
     */
    fun activateStagedBundle()

    /** Removes a staged bundle that won't be activated. */
    suspend fun discardStagedBundle()

    /**
     * The languages of the live bundle, or null when it can't be read. Throws an [OutOfMemoryError] when they
     * don't fit into the memory the app has left.
     */
    suspend fun readBundle(): List<Bundle>?

    /** Like [readBundle], for the bundle before the live one. Null, too, when there is none. */
    suspend fun readPreviousBundle(): List<Bundle>?

    /** Removes the previous bundle, which nobody needs once the live one was read. */
    suspend fun deletePreviousBundle()

    /** Removes what an update left behind that ended with the process, at any point. */
    suspend fun removeUnfinishedInstall()
    suspend fun deleteBundle()
}

/**
 * Owns the on-disk bundle layout below [baseDir]:
 * - `lingohub/` is the live bundle that [readBundle] serves;
 * - `lingohub-staging/` receives a new bundle while it is extracted and validated, until it is activated
 *   or discarded;
 * - `lingohub-old/` holds the bundle before the live one until the live one was read: the last known-good state
 *   for an install that fails or is interrupted, and for a release that doesn't fit into the memory of the app;
 * - `lingohub-temp/` holds archives while they are downloaded, and directories while they are deleted.
 */
internal class FileHelper(
    baseDir: File,
    private val maxEntries: Int = MAX_ENTRIES,
    private val maxTotalUncompressedBytes: Long = MAX_TOTAL_UNCOMPRESSED_BYTES,
    private val dispatcher: CoroutineDispatcher = diskDispatcher,
    private val downloadDispatcher: CoroutineDispatcher = Dispatchers.IO
) : IFileHelper {
    private val bundleDir = File(baseDir, BUNDLE_DIR_NAME)
    private val stagingDir = File(baseDir, "$BUNDLE_DIR_NAME-staging")
    private val backupDir = File(baseDir, "$BUNDLE_DIR_NAME-old")
    private val tempDir = File(baseDir, "$BUNDLE_DIR_NAME-temp")

    private companion object {
        // Must stay "lingohub": existing installs keep their downloaded bundle here.
        private const val BUNDLE_DIR_NAME = "lingohub"
        private const val MAX_ENTRIES = 1_000
        private const val MAX_TOTAL_UNCOMPRESSED_BYTES = 100L * 1024 * 1024
        private val json = Json { ignoreUnknownKeys = true }
    }

    override suspend fun saveArchive(download: InputStream): File = withContext(downloadDispatcher) {
        download.use { input ->
            tempDir.mkdirs()
            val archive = File.createTempFile("release", ".zip", tempDir)
            try {
                archive.outputStream().use { out ->
                    input.copyTo(out, maxTotalUncompressedBytes) { "Bundle archive rejected: larger than $it bytes" }
                }
            } catch (e: Exception) {
                archive.delete()
                throw e
            }
            archive
        }
    }

    override suspend fun stageBundle(archive: File): Unit = withContext(dispatcher) {
        try {
            stagingDir.deleteRecursively()
            if (!stagingDir.mkdirs()) {
                throw IOException("Failed to create staging directory: ${stagingDir.absolutePath}")
            }
            extractInto(stagingDir, archive)
            // Decode the staged bundle before it can replace the live one, so
            // a release with malformed content can never destroy the last
            // known-good bundle.
            try {
                forEachBundle(stagingDir) { }
            } catch (e: Exception) {
                throw IOException("Bundle archive rejected: content failed to parse", e)
            }
        } catch (e: Exception) {
            stagingDir.deleteRecursively()
            throw e
        } catch (e: OutOfMemoryError) {
            stagingDir.deleteRecursively()
            throw IOException("Bundle archive rejected: too large for the memory of the app", e)
        } finally {
            archive.delete()
        }
    }

    override suspend fun discardStagedBundle(): Unit = withContext(dispatcher) {
        stagingDir.deleteRecursively()
    }

    /**
     * Extracts by the list of files at the end of the archive. A download that was cut off doesn't have it, while
     * reading the archive from its start can't tell a missing file from the end of the archive.
     */
    private fun extractInto(targetDir: File, archive: File) {
        val targetPrefix = targetDir.canonicalPath + File.separator
        val seenPaths = mutableSetOf<String>()
        var entryCount = 0
        var remainingBytes = maxTotalUncompressedBytes

        // Throws for a file that is not a ZIP archive.
        ZipFile(archive).use { zip ->
            for (entry in zip.entries()) {
                if (++entryCount > maxEntries) {
                    throw IOException("Bundle archive rejected: more than $maxEntries entries")
                }

                val file = File(targetDir, entry.name)
                val canonicalPath = file.canonicalPath
                if (!canonicalPath.startsWith(targetPrefix)) {
                    throw IOException("Bundle archive rejected: entry escapes target directory: ${entry.name}")
                }
                if (!seenPaths.add(canonicalPath)) {
                    throw IOException("Bundle archive rejected: duplicate entry: ${entry.name}")
                }

                if (entry.isDirectory) {
                    if (!file.isDirectory && !file.mkdirs()) {
                        throw IOException("Failed to create directory: ${file.absolutePath}")
                    }
                    continue
                }

                if (!entry.name.endsWith(".json")) {
                    throw IOException("Bundle archive rejected: unexpected non-JSON entry: ${entry.name}")
                }

                val parent = file.parentFile
                if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
                    throw IOException("Failed to create directory: ${parent.absolutePath}")
                }

                // Unlike ZipInputStream, ZipFile leaves it to its caller to compare the checksum.
                val checksum = CRC32()
                CheckedInputStream(zip.getInputStream(entry), checksum).use { input ->
                    file.outputStream().use { out ->
                        remainingBytes -= input.copyTo(out, remainingBytes) {
                            "Bundle archive rejected: uncompressed size exceeds $maxTotalUncompressedBytes bytes"
                        }
                    }
                }
                if (checksum.value != entry.crc) {
                    throw IOException("Bundle archive rejected: damaged entry: ${entry.name}")
                }
            }
        }

        if (entryCount == 0) {
            throw IOException("Bundle archive rejected: no entries found")
        }
    }

    /** Copies at most [maxBytes] and returns their number; more than that is an error with the given message. */
    private fun InputStream.copyTo(out: OutputStream, maxBytes: Long, tooLarge: (Long) -> String): Long {
        var copiedBytes = 0L
        val buffer = ByteArray(8192)
        while (true) {
            val count = read(buffer)
            if (count == -1) return copiedBytes
            copiedBytes += count
            if (copiedBytes > maxBytes) throw IOException(tooLarge(maxBytes))
            out.write(buffer, 0, count)
        }
    }

    override fun activateStagedBundle() {
        try {
            // A previous bundle that is still there was needed: the live one could never be read
            if (backupDir.exists()) bundleDir.moveAwayAndDelete()
            if (bundleDir.exists() && !bundleDir.renameTo(backupDir)) {
                throw IOException("Failed to move current bundle aside: ${bundleDir.absolutePath}")
            }
            if (!stagingDir.renameTo(bundleDir)) {
                backupDir.renameTo(bundleDir)
                throw IOException("Failed to activate new bundle: ${bundleDir.absolutePath}")
            }
        } catch (e: Exception) {
            stagingDir.deleteRecursively()
            throw e
        }
    }

    override suspend fun readBundle(): List<Bundle>? = withContext(dispatcher) {
        if (recoverInterruptedInstall()) read(bundleDir) else null
    }

    override suspend fun readPreviousBundle(): List<Bundle>? = withContext(dispatcher) {
        if (backupDir.exists()) read(backupDir) else null
    }

    private fun read(dir: File): List<Bundle>? = try {
        val grouped = parseBundleDir(dir)
        grouped.forEach {
            LingoHubLogger.logger.onDebug("read '${it.iso}' bundle with ${it.items.size} items")
        }
        grouped
    } catch (e: Exception) {
        LingoHubLogger.logger.onError("Could not read LingoHub package", e)
        null
    }

    private fun parseBundleDir(dir: File): List<Bundle> {
        val itemsByIso = LinkedHashMap<String, ArrayList<Item>>()
        // Every language repeats the keys of a file, so all of them share one copy.
        val keys = HashMap<String, String>()

        forEachBundle(dir) { bundle ->
            val items = itemsByIso.getOrPut(bundle.iso) { ArrayList(bundle.items.size) }
            bundle.items.mapTo(items) { item -> item.copy(key = keys.getOrPut(item.key) { item.key }) }
        }

        return itemsByIso.map { (iso, items) -> Bundle(iso, items) }
    }

    /**
     * Reads the files one language at a time: a release can be larger than the memory an app has left, so neither
     * a whole file nor all of its languages may be held in memory just to read it.
     */
    @OptIn(ExperimentalSerializationApi::class)
    private fun forEachBundle(dir: File, action: (Bundle) -> Unit) {
        // Null also when the disk can't be read, which must not pass for a release without files
        val files = dir.listFiles() ?: if (dir.exists()) throw IOException("Failed to list ${dir.absolutePath}") else emptyArray()
        val bundleFiles = files.filter { it.isFile }
        LingoHubLogger.logger.onDebug("found files: ${bundleFiles.map { it.name }}")

        bundleFiles.forEach { file ->
            file.inputStream().use { stream ->
                json.decodeToSequence<Bundle>(stream, DecodeSequenceMode.ARRAY_WRAPPED).forEach(action)
            }
        }
    }

    override suspend fun deletePreviousBundle(): Unit = withContext(dispatcher) {
        if (backupDir.exists()) backupDir.moveAwayAndDelete()
    }

    override suspend fun removeUnfinishedInstall(): Unit = withContext(dispatcher) {
        stagingDir.deleteRecursively()
        tempDir.deleteRecursively()
    }

    /** The directory is gone at once: should the process end now, nobody finds a part of the bundle in it. */
    private fun File.moveAwayAndDelete() {
        tempDir.mkdirs()
        val deleted = File(tempDir, "$name-${System.nanoTime()}")
        (if (renameTo(deleted)) deleted else this).deleteRecursively()
    }

    override suspend fun deleteBundle(): Unit = withContext(dispatcher) {
        LingoHubLogger.logger.onDebug("deleting bundle directories")
        // The recovery directories must go too: otherwise readBundle() could
        // resurrect a purged bundle from lingohub-old after an app update.
        stagingDir.deleteRecursively()
        tempDir.deleteRecursively()
        backupDir.deleteRecursively()
        bundleDir.deleteRecursively()
    }

    /**
     * If the process died between the two renames of [activateStagedBundle],
     * the live directory is gone but the previous bundle still sits in the
     * backup directory - restore it instead of serving nothing. Returns false if that fails.
     */
    private fun recoverInterruptedInstall(): Boolean {
        if (bundleDir.exists() || !backupDir.exists()) return true
        LingoHubLogger.logger.onDebug("restoring bundle from interrupted install")
        return backupDir.renameTo(bundleDir)
    }
}
