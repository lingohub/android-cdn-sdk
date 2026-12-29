package com.lingohub.android.cdn.core

import android.content.Context
import com.lingohub.android.cdn.data.Api
import com.lingohub.android.cdn.data.ICoroutineScope
import com.lingohub.android.cdn.data.PackageRequest
import com.lingohub.android.cdn.data.Preferences
import com.lingohub.android.cdn.data.Updater
import com.lingohub.android.cdn.data.model.BundleMetadata
import com.lingohub.android.cdn.data.model.Environment
import com.lingohub.android.cdn.utils.InMemorySharedPreferences
import com.lingohub.android.cdn.utils.awaitBundleTransitions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.spy
import org.mockito.kotlin.stub
import org.mockito.kotlin.whenever
import retrofit2.Response
import java.io.File
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext

/** What `configure()` does with the release stored on the device. The device test covers the first lookup of a process. */
@Timeout(20, unit = TimeUnit.SECONDS)
class StoredReleaseStartTest : BaseContextTest() {

    @TempDir
    lateinit var filesDir: File

    private val storedPreferences = spy(InMemorySharedPreferences())
    private val readStarted = CountDownLatch(1)
    private val finishReading = CountDownLatch(1)
    private val updates = BackgroundScope()

    @BeforeEach
    override fun setup() {
        super.setup()
        whenever(baseContext.filesDir).thenReturn(filesDir)
        whenever(baseContext.getSharedPreferences(any(), any())).thenReturn(storedPreferences)
        packageInfo.versionName = "1.0"
        storeRelease("v1")
        configure()
        awaitBundleTransitions()
    }

    @AfterEach
    override fun tearDown() {
        finishReading.countDown()
        awaitBundleTransitions()
        // They report their outcome on the main dispatcher, which the next test replaces
        runBlocking { updates.launched.joinAll() }
        super.tearDown()
    }

    @Test
    fun `configure() serves the stored release`() {
        assertEquals("Hello v1", greeting())
    }

    @Test
    fun `configure() doesn't read on the calling thread and lookups keep the loaded release meanwhile`() {
        holdTheNextRead()
        storeRelease("v2")

        configure()

        readStarted.await()
        assertEquals("Hello v1", greeting())
        finishReading.countDown()
        awaitBundleTransitions()
        assertEquals("Hello v2", greeting())
    }

    @Test
    fun `a release of an older app version is gone before the update check reports what is installed`() {
        LingoHub.preferences.saveBundleMetadata(BundleMetadata("release-of-the-old-app", "0.9"))
        holdTheNextRead()
        val checks = LinkedBlockingQueue<Check>()

        configure()
        updateInBackground(checks)

        readStarted.await()
        assertNull(checks.poll(200, TimeUnit.MILLISECONDS), "The check must wait")
        finishReading.countDown()
        val check = checks.poll(10, TimeUnit.SECONDS)
        assertNotNull(check)
        assertEquals(false, check?.releaseOnDisk)
        assertNull(check?.request?.clientRelease)
        assertNull(greeting())
    }

    @Test
    fun `the update check reports the stored release`() {
        LingoHub.preferences.saveBundleMetadata(BundleMetadata("installed-release", "1.0"))
        val checks = LinkedBlockingQueue<Check>()

        configure()
        updateInBackground(checks)

        val check = checks.poll(10, TimeUnit.SECONDS)
        assertEquals(true, check?.releaseOnDisk)
        assertEquals("installed-release", check?.request?.clientRelease)
    }

    @Test
    fun `an update asked for before the app configured the SDK again never checks`() {
        holdTheNextRead()
        val checks = LinkedBlockingQueue<Check>()
        configure()
        val cycle = updateInBackground(checks)
        readStarted.await()

        // The app switches to another key while the update still waits for the stored release
        configure("another-api-key")
        finishReading.countDown()
        runBlocking { cycle.join() }

        assertEquals(emptyList<Check>(), checks.toList())
    }

    @Test
    fun `an update asked for while the app configures the SDK again never checks`() {
        val checks = LinkedBlockingQueue<Check>()
        recordChecks(checks)
        // Another thread of the app calls update() before configure() is done
        whenever(packageManger.getPackageInfo("", 0)).thenAnswer {
            LingoHub.update()
            packageInfo
        }

        configure("another-api-key")
        runBlocking { updates.launched.single().join() }

        assertEquals(emptyList<Check>(), checks.toList())
    }

    @Test
    fun `two threads that configure the SDK take turns`() {
        val firstIsRunning = CountDownLatch(1)
        val finishFirst = CountDownLatch(1)
        val keysSeen = LinkedBlockingQueue<String>()
        whenever(packageManger.getPackageInfo("", 0)).thenAnswer {
            keysSeen += LingoHub.apiKey.orEmpty()
            firstIsRunning.countDown()
            finishFirst.await()
            packageInfo
        }

        val first = thread { configure("first-api-key") }
        firstIsRunning.await()
        val second = thread { configure("second-api-key") }
        try {
            while (!second.waitsToConfigure() && keysSeen.size == 1) Thread.sleep(1)
            assertEquals(listOf("first-api-key"), keysSeen.toList(), "The second call must wait for the first one")
        } finally {
            finishFirst.countDown()
            listOf(first, second).forEach { it.join() }
        }
        awaitBundleTransitions()

        assertEquals(listOf("first-api-key", "second-api-key"), keysSeen.toList())
    }

    /** Whether it is held back by the lock of configure(), not by one of the mocks. */
    private fun Thread.waitsToConfigure() =
        state == Thread.State.BLOCKED && stackTrace.firstOrNull()?.className == LingoHub::class.java.name

    @Test
    fun `an update cycle that is superseded doesn't wait for configure()`() {
        val generation = LingoHub.configurationGeneration
        var stillConfigured: Boolean? = null
        whenever(packageManger.getPackageInfo("", 0)).thenAnswer {
            // The cycle ends on the main thread while another thread of the app configures the SDK
            val cycle = CompletableFuture.supplyAsync { LingoHub.runIfConfigured(generation) { } }
            stillConfigured = runCatching { cycle.get(5, TimeUnit.SECONDS) }.getOrNull()
            packageInfo
        }

        configure()

        assertEquals(false, stillConfigured)
    }

    @Test
    fun `an outdated release is only removed from the storage it is in`(@TempDir otherFilesDir: File) {
        // Such as the storage that is available before the user unlocks the device, and the one after
        val otherPreferences = InMemorySharedPreferences()
        val otherContext: Context = mock()
        whenever(otherContext.packageManager).thenReturn(packageManger)
        whenever(otherContext.packageName).thenReturn("")
        whenever(otherContext.filesDir).thenReturn(otherFilesDir)
        whenever(otherContext.getSharedPreferences(any(), any())).thenReturn(otherPreferences)
        storeRelease("of the other storage", otherFilesDir)
        Preferences(otherContext).saveBundleMetadata(BundleMetadata("installed-release", "1.0"))
        LingoHub.preferences.saveBundleMetadata(BundleMetadata("release-of-the-old-app", "0.9"))
        holdTheNextRead()

        configure()
        readStarted.await()
        LingoHub.configure(otherContext, "test-api-key", Environment.TEST)
        finishReading.countDown()
        awaitBundleTransitions()

        assertEquals("Hello of the other storage", greeting())
        assertEquals("installed-release", LingoHub.preferences.getBundleMetadata()?.bundleIdentifier)
        assertEquals(emptyList<String>(), filesDir.list()?.toList())
    }

    @Test
    fun `update() reports a missing configuration until the first configure() is done`() {
        // As in a process that has just started
        LingoHub::class.java.getDeclaredField("updater").apply { isAccessible = true }.set(LingoHub, null)
        var error: Throwable? = null
        whenever(packageManger.getPackageInfo("", 0)).thenAnswer {
            error = runCatching { LingoHub.update() }.exceptionOrNull()
            packageInfo
        }

        configure()

        assertInstanceOf(LingoHubSDKError::class.java, error)
    }

    @Test
    fun `configure() removes what an interrupted update left behind`() {
        val staged = File(filesDir, "lingohub-staging").apply { mkdirs() }
        File(staged, "strings.json").writeText("[]")
        val downloads = File(filesDir, "lingohub-temp").apply { mkdirs() }
        File(downloads, "release1.zip").writeText("half an archive")

        configure()
        awaitBundleTransitions()

        assertEquals(listOf("lingohub"), filesDir.list()?.toList())
        assertEquals("Hello v1", greeting())
    }

    private data class Check(val apiKey: String, val request: PackageRequest, val releaseOnDisk: Boolean)

    /** Asks for an update that records its check instead of sending it, and returns its cycle. */
    private fun updateInBackground(checks: MutableCollection<Check>): Job {
        recordChecks(checks)
        LingoHub.update()
        return updates.launched.single()
    }

    /** From now on, until the SDK is configured again. */
    private fun recordChecks(checks: MutableCollection<Check>) {
        val api: Api = mock()
        api.stub {
            onBlocking { getBundleInfo(any(), any()) } doSuspendableAnswer {
                checks += Check(it.getArgument(0), it.getArgument(1), File(filesDir, "lingohub").exists())
                Response.error(404, "".toResponseBody())
            }
        }
        LingoHub.api = api
        LingoHub.updater = Updater(updates)
    }

    private fun configure(apiKey: String = "test-api-key") = LingoHub.configure(baseContext, apiKey, Environment.TEST)

    private fun greeting() = LingoHub.getRepository(Locale.ENGLISH).getText("greeting")

    /** `configure()` looks at the installed release's metadata before it reads the release. */
    private fun holdTheNextRead() {
        doAnswer {
            readStarted.countDown()
            finishReading.await()
            it.callRealMethod()
        }.whenever(storedPreferences).getString(Preferences.BUNDLE_ID, null)
    }

    private fun storeRelease(version: String, storage: File = filesDir) {
        File(storage, "lingohub").mkdirs()
        File(storage, "lingohub/strings.json").writeText(
            """[{"iso":"en","items":[{"key":"greeting","type":"TEXT","value":"Hello $version"}]}]"""
        )
    }

    private class BackgroundScope : ICoroutineScope {
        override val coroutineContext: CoroutineContext = Dispatchers.Default
        val launched = mutableListOf<Job>()

        override fun launch(block: suspend CoroutineScope.() -> Unit): Job =
            CoroutineScope(Dispatchers.Default).launch { block() }.also { launched += it }
    }
}
