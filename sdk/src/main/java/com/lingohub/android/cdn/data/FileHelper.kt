package com.lingohub.android.cdn.data

import com.lingohub.android.cdn.data.model.Bundle
import com.lingohub.android.cdn.data.model.Item
import com.lingohub.android.cdn.utils.LingoHubLogger
import kotlinx.coroutines.CoroutineDispatcher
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
    /** Extracts and validates a release archive next to the live bundle, for [activateStagedBundle]. */
    suspend fun stageBundle(inputStream: InputStream)

    /** Makes the staged bundle the live one. Blocking, but brief: two renames and removing the replaced bundle. */
    fun activateStagedBundle()

    /** Removes a staged bundle that won't be activated. */
    suspend fun discardStagedBundle()

    /**
     * The languages of the live bundle, or null when it can't be read. Throws an [OutOfMemoryError] when they
     * don't fit into the memory the app has left.
     */
    suspend fun readBundle(): List<Bundle>?
    suspend fun deleteBundle()
}

/**
 * Owns the on-disk bundle layout below [baseDir]:
 * - `lingohub/` is the live bundle that [readBundle] serves;
 * - `lingohub-staging/` receives a new bundle while it is extracted and validated, until it is activated
 *   or discarded;
 * - `lingohub-old/` briefly holds the previous bundle during the swap so a
 *   failed or interrupted install can roll back to the last known-good state.
 */
internal class FileHelper(
    baseDir: File,
    private val maxEntries: Int = MAX_ENTRIES,
    private val maxTotalUncompressedBytes: Long = MAX_TOTAL_UNCOMPRESSED_BYTES,
    private val dispatcher: CoroutineDispatcher = diskDispatcher
) : IFileHelper {
    private val bundleDir = File(baseDir, BUNDLE_DIR_NAME)
    private val stagingDir = File(baseDir, "$BUNDLE_DIR_NAME-staging")
    private val backupDir = File(baseDir, "$BUNDLE_DIR_NAME-old")

    private companion object {
        // Must stay "lingohub": existing installs keep their downloaded bundle here.
        private const val BUNDLE_DIR_NAME = "lingohub"
        // Entries have to end with .json, so none can replace the archive while it is extracted.
        private const val ARCHIVE_FILE_NAME = "release.zip"
        private const val MAX_ENTRIES = 1_000
        private const val MAX_TOTAL_UNCOMPRESSED_BYTES = 100L * 1024 * 1024
        private val json = Json { ignoreUnknownKeys = true }
    }

    override suspend fun stageBundle(inputStream: InputStream): Unit = withContext(dispatcher) {
        stagingDir.deleteRecursively()
        if (!stagingDir.mkdirs()) {
            throw IOException("Failed to create staging directory: ${stagingDir.absolutePath}")
        }
        try {
            // In the staging directory, so that every way a failed or interrupted install is cleaned up removes it.
            val archive = File(stagingDir, ARCHIVE_FILE_NAME)
            saveArchive(archive, inputStream)
            extractInto(stagingDir, archive)
            if (!archive.delete()) {
                throw IOException("Failed to delete the extracted archive: ${archive.absolutePath}")
            }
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
        }
    }

    override suspend fun discardStagedBundle(): Unit = withContext(dispatcher) {
        stagingDir.deleteRecursively()
    }

    private fun saveArchive(archive: File, inputStream: InputStream) {
        inputStream.use { input ->
            archive.outputStream().use { out ->
                input.copyTo(out, maxTotalUncompressedBytes) { "Bundle archive rejected: larger than $it bytes" }
            }
        }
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
            backupDir.deleteRecursively()
            if (bundleDir.exists() && !bundleDir.renameTo(backupDir)) {
                throw IOException("Failed to move current bundle aside: ${bundleDir.absolutePath}")
            }
            if (!stagingDir.renameTo(bundleDir)) {
                backupDir.renameTo(bundleDir)
                throw IOException("Failed to activate new bundle: ${bundleDir.absolutePath}")
            }
            backupDir.deleteRecursively()
        } catch (e: Exception) {
            stagingDir.deleteRecursively()
            throw e
        }
    }

    override suspend fun readBundle(): List<Bundle>? = withContext(dispatcher) {
        recoverInterruptedInstall()
        try {
            val grouped = parseBundleDir(bundleDir)
            grouped.forEach {
                LingoHubLogger.logger.onDebug("read '${it.iso}' bundle with ${it.items.size} items")
            }
            grouped
        } catch (e: Exception) {
            LingoHubLogger.logger.onError("Could not read LingoHub package", e)
            null
        }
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
        val bundleFiles = dir.listFiles()?.filter { it.isFile }.orEmpty()
        LingoHubLogger.logger.onDebug("found files: ${bundleFiles.map { it.name }}")

        bundleFiles.forEach { file ->
            file.inputStream().use { stream ->
                json.decodeToSequence<Bundle>(stream, DecodeSequenceMode.ARRAY_WRAPPED).forEach(action)
            }
        }
    }

    override suspend fun deleteBundle(): Unit = withContext(dispatcher) {
        LingoHubLogger.logger.onDebug("deleting bundle directories")
        // The recovery directories must go too: otherwise readBundle() could
        // resurrect a purged bundle from lingohub-old after an app update.
        stagingDir.deleteRecursively()
        backupDir.deleteRecursively()
        bundleDir.deleteRecursively()
    }

    /**
     * If the process died between the two renames of [activateStagedBundle],
     * the live directory is gone but the previous bundle still sits in the
     * backup directory - restore it instead of serving nothing.
     */
    private fun recoverInterruptedInstall() {
        if (!bundleDir.exists() && backupDir.exists()) {
            LingoHubLogger.logger.onDebug("restoring bundle from interrupted install")
            backupDir.renameTo(bundleDir)
        }
    }
}
