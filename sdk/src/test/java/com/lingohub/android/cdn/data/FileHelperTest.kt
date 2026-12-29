package com.lingohub.android.cdn.data

import com.lingohub.android.cdn.data.model.Bundle
import com.lingohub.android.cdn.data.model.Item
import com.lingohub.android.cdn.utils.LingoHubLogLevel
import com.lingohub.android.cdn.utils.LingoHubLogger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FileHelperTest {
    @TempDir
    lateinit var tempDir: File
    private lateinit var fileHelper: FileHelper
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    private val bundleDir get() = File(tempDir, "lingohub")
    private val stagingDir get() = File(tempDir, "lingohub-staging")
    private val backupDir get() = File(tempDir, "lingohub-old")

    @BeforeEach
    fun setup() {
        LingoHubLogger.init(LingoHubLogLevel.NONE)
        fileHelper = FileHelper(tempDir)
    }

    @Test
    fun `test installBundle extracts files correctly`() = runTest {
        val zipBytes = createTestZip(mapOf(
            "en.json" to json.encodeToString(listOf(bundle("en", "test", "Test"))),
            "de.json" to json.encodeToString(listOf(bundle("de", "test", "Testen")))
        ))

        fileHelper.installBundle(ByteArrayInputStream(zipBytes))

        val extractedFiles = bundleDir.listFiles()?.sortedBy { it.name } ?: emptyList()
        assertEquals(2, extractedFiles.size)
        assertEquals("de.json", extractedFiles[0].name)
        assertEquals("en.json", extractedFiles[1].name)
        assertFalse(stagingDir.exists(), "staging directory should be gone after install")
        assertFalse(backupDir.exists(), "there is no previous bundle")
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test
    fun `test installBundle replaces the previous bundle`() = runTest {
        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hello"))
        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hi there"))

        val result = fileHelper.readBundle()
        assertEquals("Hi there", result?.single()?.items?.single()?.value)
    }

    @Test
    fun `the previous bundle stays until the live one was read`() = runTest {
        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hello"))
        assertNull(fileHelper.readPreviousBundle())

        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hi there"))
        assertEquals("Hello", fileHelper.readPreviousBundle()?.greeting())

        fileHelper.deletePreviousBundle()
        assertNull(fileHelper.readPreviousBundle())
        assertEquals("Hi there", fileHelper.readBundle()?.greeting())
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test
    fun `a release replaces a live bundle that couldn't be read, and the previous one stays`() = runTest {
        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hello"))
        fileHelper.installBundle(zipWithBundle("en", "greeting", "too large"))

        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hi there"))

        assertEquals("Hi there", fileHelper.readBundle()?.greeting())
        assertEquals("Hello", fileHelper.readPreviousBundle()?.greeting())
        assertEquals(listOf("lingohub-old/en.json"), leftovers())
    }

    @Test
    fun `what an interrupted update left behind is removed, the bundles stay`() = runTest {
        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hello"))
        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hi there"))
        fileHelper.stageBundle(fileHelper.saveArchive(zipWithBundle("en", "greeting", "staged")))
        fileHelper.saveArchive(zipWithBundle("en", "greeting", "downloaded"))
        assertEquals(3, leftovers().size)

        FileHelper(tempDir).removeUnfinishedInstall()

        assertEquals(listOf("lingohub-old/en.json"), leftovers())
        assertEquals("Hi there", fileHelper.readBundle()?.greeting())
        assertEquals("Hello", fileHelper.readPreviousBundle()?.greeting())
    }

    @Test
    fun `an archive can be downloaded while the bundles are read and replaced`() = runTest {
        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hello"))
        val archive = fileHelper.saveArchive(zipWithBundle("en", "greeting", "downloaded first"))

        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hi there"))
        fileHelper.readBundle()
        fileHelper.deletePreviousBundle()

        fileHelper.stageBundle(archive)
        fileHelper.activateStagedBundle()
        assertEquals("downloaded first", fileHelper.readBundle()?.greeting())
    }

    @Test
    fun `a staged bundle goes live only once activated`() = runTest {
        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hello"))

        fileHelper.stageBundle(fileHelper.saveArchive(zipWithBundle("en", "greeting", "Hi there")))
        assertEquals("Hello", fileHelper.readBundle()?.single()?.items?.single()?.value)

        fileHelper.activateStagedBundle()
        assertEquals("Hi there", fileHelper.readBundle()?.single()?.items?.single()?.value)
        assertFalse(stagingDir.exists(), "staging directory should be gone after the activation")
    }

    @Test
    fun `a discarded staged bundle leaves the live bundle alone`() = runTest {
        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hello"))

        fileHelper.stageBundle(fileHelper.saveArchive(zipWithBundle("en", "greeting", "Hi there")))
        fileHelper.discardStagedBundle()

        assertEquals("Hello", fileHelper.readBundle()?.single()?.items?.single()?.value)
        assertFalse(stagingDir.exists(), "staging leftovers must be cleaned up")
    }

    @Test
    fun `installBundle rejects entries escaping the target directory`() = runTest {
        val zipBytes = createTestZip(mapOf("../evil.json" to "[]"))

        assertInstallFails(zipBytes)
        assertFalse(File(tempDir, "evil.json").exists(), "traversal entry must not be written outside the bundle directory")
    }

    @Test
    fun `installBundle rejects non-JSON entries`() = runTest {
        val zipBytes = createTestZip(mapOf(
            "en.json" to "[]",
            "payload.dex" to "junk"
        ))

        assertInstallFails(zipBytes)
    }

    @Test
    fun `installBundle rejects entries resolving to the same file`() = runTest {
        // ZipOutputStream refuses literal duplicates, but distinct entry names
        // can still collapse onto the same canonical path.
        val zipBytes = createTestZip(linkedMapOf(
            "en.json" to "[]",
            "./en.json" to "[]"
        ))

        assertInstallFails(zipBytes)
    }

    @Test
    fun `installBundle rejects archives with too many entries`() = runTest {
        fileHelper = FileHelper(tempDir, maxEntries = 3)
        val zipBytes = createTestZip((1..4).associate { "file$it.json" to "[]" })

        assertInstallFails(zipBytes)
    }

    @Test
    fun `installBundle rejects archives exceeding the uncompressed size limit`() = runTest {
        val zipBytes = createTestZip(mapOf("en.json" to "[" + " ".repeat(100_000) + "]"))
        assertTrue(zipBytes.size < 1_000)
        fileHelper = FileHelper(tempDir, maxTotalUncompressedBytes = 50_000)

        assertInstallFails(zipBytes)
    }

    @Test
    fun `installBundle rejects archives that are larger than the limit themselves`() = runTest {
        val zipBytes = createTestZip(mapOf("en.json" to "[]"))
        fileHelper = FileHelper(tempDir, maxTotalUncompressedBytes = zipBytes.size - 1L)

        assertInstallFails(zipBytes)
    }

    @Test
    fun `installBundle rejects content that is not a ZIP archive`() = runTest {
        assertInstallFails("<html>gateway error</html>".toByteArray())
    }

    @Test
    fun `an archive cut off at any point is rejected and leaves the installed bundle alone`() = runTest {
        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hello"))
        val zipBytes = createTestZip(mapOf(
            "en.json" to json.encodeToString(listOf(bundle("en", "greeting", "Hi there"))),
            "de.json" to json.encodeToString(listOf(bundle("de", "greeting", "Hallo")))
        ))

        for (length in zipBytes.indices) {
            assertInstallFails(zipBytes.copyOf(length))
            assertEquals(emptyList<String>(), leftovers(), "nothing may be left after $length bytes")
        }

        assertEquals("Hello", fileHelper.readBundle()?.single()?.items?.single()?.value)
    }

    @Test
    fun `installBundle rejects an archive with a damaged entry`() = runTest {
        val content = json.encodeToString(listOf(bundle("en", "greeting", "Hello")))
        val zipBytes = createStoredZip("en.json", content.toByteArray())
        val position = String(zipBytes, Charsets.ISO_8859_1).indexOf("Hello")
        zipBytes[position] = 'J'.code.toByte()

        assertInstallFails(zipBytes)
    }

    @Test
    fun `installBundle closes the download and removes the archive`() = runTest {
        var closed = false
        val download = object : FilterInputStream(zipWithBundle("en", "greeting", "Hello")) {
            override fun close() {
                closed = true
                super.close()
            }
        }

        fileHelper.installBundle(download)

        assertTrue(closed)
        assertEquals(listOf("en.json"), bundleDir.list()?.toList())
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test
    fun `a download that breaks off leaves nothing behind`() = runTest {
        var closed = false
        val download = object : InputStream() {
            private var bytes = 0
            override fun read(): Int = if (bytes++ < 10_000) 'P'.code else throw IOException("connection lost")
            override fun close() {
                closed = true
            }
        }

        assertThrows(IOException::class.java) { runBlocking { fileHelper.saveArchive(download) } }

        assertTrue(closed)
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test
    fun `installBundle rejects bundles whose JSON content does not parse`() = runTest {
        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hello"))

        val badZip = createTestZip(mapOf("en.json" to "this is not bundle json"))
        assertInstallFails(badZip)

        val result = fileHelper.readBundle()
        assertEquals("Hello", result?.single()?.items?.single()?.value, "malformed release must not replace the last known-good bundle")
        assertFalse(stagingDir.exists(), "staging leftovers must be cleaned up")
    }

    @Test
    fun `deleteBundle removes the recovery directories too`() = runTest {
        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hello"))

        // Interrupted-install state plus a stale staging leftover.
        assertTrue(bundleDir.renameTo(backupDir))
        stagingDir.mkdirs()
        fileHelper.saveArchive(zipWithBundle("en", "greeting", "downloaded"))

        fileHelper.deleteBundle()

        assertEquals(emptyList<Bundle>(), fileHelper.readBundle(), "purged bundle must not be resurrected from lingohub-old")
        assertEquals(emptyList<String>(), tempDir.list()?.toList())
    }

    @Test
    fun `failed install preserves the previous bundle`() = runTest {
        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hello"))

        // Fails after the first entry was already extracted into staging.
        val badZip = createTestZip(mapOf(
            "en.json" to json.encodeToString(listOf(bundle("en", "greeting", "REPLACED"))),
            "payload.bin" to "junk"
        ))
        assertInstallFails(badZip)

        val result = fileHelper.readBundle()
        assertEquals("Hello", result?.single()?.items?.single()?.value, "last known-good bundle must survive a failed install")
        assertFalse(stagingDir.exists(), "staging leftovers must be cleaned up")
    }

    @Test
    fun `readBundle recovers a bundle from an interrupted install`() = runTest {
        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hello"))

        // Simulate a process death between the two renames of the swap:
        // the live directory is gone, the old bundle still sits in backup.
        assertTrue(bundleDir.renameTo(backupDir))

        val result = fileHelper.readBundle()
        assertEquals("Hello", result?.single()?.items?.single()?.value)
        assertTrue(bundleDir.exists(), "recovered bundle should be live again")
        assertFalse(backupDir.exists())
    }

    @Test
    fun `a live bundle whose directory can't be read is not an empty one`() = runTest {
        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hello"))
        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hi there"))
        bundleDir.deleteRecursively()
        bundleDir.writeText("not a directory")

        assertNull(fileHelper.readBundle())
        assertEquals("Hello", fileHelper.readPreviousBundle()?.greeting())
    }

    @Test
    fun `a bundle that can't be recovered is not an empty one`() = runTest {
        fileHelper.installBundle(zipWithBundle("en", "greeting", "Hello"))
        assertTrue(bundleDir.renameTo(backupDir))
        assumeTrue(tempDir.setWritable(false) && !File(tempDir, "probe").mkdir(), "this user can write everywhere")

        try {
            assertNull(fileHelper.readBundle())
            assertEquals("Hello", fileHelper.readPreviousBundle()?.greeting())
        } finally {
            tempDir.setWritable(true)
        }
    }

    @Test
    fun `test readBundle reads and groups bundles correctly`() = runTest {
        bundleDir.mkdirs()
        File(bundleDir, "en1.json").writeText(json.encodeToString(listOf(bundle("en", "key1", "Value 1"))))
        File(bundleDir, "en2.json").writeText(json.encodeToString(listOf(bundle("en", "key2", "Value 2"))))
        File(bundleDir, "de.json").writeText(json.encodeToString(listOf(bundle("de", "key1", "Wert 1"))))

        val result = fileHelper.readBundle()
        assertNotNull(result, "readBundle should not return null")

        val bundles = result?.groupBy { it.iso }
        val enBundles = bundles?.get("en")
        val deBundles = bundles?.get("de")

        assertNotNull(enBundles, "English bundles should exist")
        assertEquals(1, enBundles?.size, "Should have one merged English bundle")
        assertEquals(2, enBundles?.first()?.items?.size, "English bundle should have 2 items")

        assertNotNull(deBundles, "German bundles should exist")
        assertEquals(1, deBundles?.size, "Should have one German bundle")
        assertEquals(1, deBundles?.first()?.items?.size, "German bundle should have 1 item")

        assertEquals(listOf("key1", "key2"), enBundles?.first()?.items?.map { it.key }?.sorted())
        assertEquals(listOf("key1"), deBundles?.first()?.items?.map { it.key })
    }

    @Test
    fun `readBundle merges the languages of several files in the order it reads them`() = runTest {
        bundleDir.mkdirs()
        File(bundleDir, "a.json").writeText(
            json.encodeToString(listOf(bundle("en", "a", "A"), bundle("de", "a", "A de"), bundle("en", "a", "Again")))
        )
        File(bundleDir, "b.json").writeText(json.encodeToString(listOf(bundle("de", "b", "B de"))))

        val items = fileHelper.readBundle().orEmpty().associate { bundle -> bundle.iso to bundle.items.map { it.value } }

        assertEquals(setOf("en", "de"), items.keys)
        assertEquals(listOf("A", "Again"), items["en"])
        assertEquals(setOf("A de", "B de"), items["de"]?.toSet())
    }

    @Test
    fun `the languages of a release share their keys`() = runTest {
        bundleDir.mkdirs()
        File(bundleDir, "a.json").writeText(
            json.encodeToString(listOf(bundle("en", "greeting", "Hello"), bundle("de", "greeting", "Hallo")))
        )

        val keys = fileHelper.readBundle().orEmpty().map { it.items.single().key }

        assertEquals(listOf("greeting", "greeting"), keys)
        assertSame(keys.first(), keys.last())
    }

    @Test
    fun `an empty file of a release has no languages`() = runTest {
        fileHelper.installBundle(ByteArrayInputStream(createTestZip(mapOf("empty.json" to "[]"))))

        assertEquals(emptyList<Bundle>(), fileHelper.readBundle())
    }

    @Test
    fun `installBundle rejects a file that breaks off or goes on after its end`() = runTest {
        val content = json.encodeToString(listOf(bundle("en", "greeting", "Hello"), bundle("de", "greeting", "Hallo")))

        assertInstallFails(createTestZip(mapOf("en.json" to content.dropLast(1))))
        assertInstallFails(createTestZip(mapOf("en.json" to content.dropLast(content.length / 2))))
        assertInstallFails(createTestZip(mapOf("en.json" to "$content]")))
        assertInstallFails(createTestZip(mapOf("en.json" to content.drop(1).dropLast(1))))
        assertInstallFails(createTestZip(mapOf("en.json" to "")))
    }

    @Test
    fun `test readBundle returns null on invalid JSON`() = runTest {
        bundleDir.mkdirs()
        File(bundleDir, "invalid.json").writeText("invalid json")
        val result = fileHelper.readBundle()
        assertNull(result, "readBundle should return null for invalid JSON")
    }

    @Test
    fun `test readBundle returns empty list when no bundle exists`() = runTest {
        val result = fileHelper.readBundle()
        assertEquals(emptyList<Bundle>(), result)
    }

    @Test
    fun `test deleteBundle removes all files`() = runTest {
        bundleDir.mkdirs()
        File(bundleDir, "test1.json").writeText("test1")
        File(bundleDir, "subdir").mkdir()
        File(bundleDir, "subdir/test3.json").writeText("test3")

        fileHelper.deleteBundle()

        assertFalse(bundleDir.exists(), "bundle directory should be deleted")
    }

    /** Stages and activates a release archive, as an update cycle does. */
    private suspend fun FileHelper.installBundle(download: InputStream) {
        stageBundle(saveArchive(download))
        activateStagedBundle()
    }

    /** The files outside the live bundle. */
    private fun leftovers() = tempDir.walk()
        .filter { it.isFile && !it.startsWith(bundleDir) }
        .map { it.toRelativeString(tempDir) }
        .toList()

    private fun List<Bundle>.greeting() = single().items.single().value

    private suspend fun assertInstallFails(zipBytes: ByteArray) {
        try {
            fileHelper.installBundle(ByteArrayInputStream(zipBytes))
            fail<Unit>("expected installBundle to fail")
        } catch (expected: IOException) {
            // expected
        }
    }

    private fun bundle(iso: String, key: String, value: String) =
        Bundle(iso = iso, items = listOf(Item(key = key, type = "TEXT", value = value)))

    private fun zipWithBundle(iso: String, key: String, value: String): ByteArrayInputStream =
        ByteArrayInputStream(createTestZip(mapOf("$iso.json" to json.encodeToString(listOf(bundle(iso, key, value))))))

    /** An uncompressed entry: a changed byte is only noticed by its checksum. */
    private fun createStoredZip(name: String, content: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry(name).apply {
                method = ZipEntry.STORED
                size = content.size.toLong()
                crc = CRC32().apply { update(content) }.value
            })
            zos.write(content)
        }
        return baos.toByteArray()
    }

    private fun createTestZip(files: Map<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            files.forEach { (name, content) ->
                val entry = ZipEntry(name)
                zos.putNextEntry(entry)
                zos.write(content.toByteArray())
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }
}
