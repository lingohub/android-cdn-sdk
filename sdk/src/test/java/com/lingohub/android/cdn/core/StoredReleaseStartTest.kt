package com.lingohub.android.cdn.core

import com.lingohub.android.cdn.data.Api
import com.lingohub.android.cdn.data.ICoroutineScope
import com.lingohub.android.cdn.data.Preferences
import com.lingohub.android.cdn.data.Updater
import com.lingohub.android.cdn.data.model.Environment
import com.lingohub.android.cdn.utils.awaitBundleTransitions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.stub
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import retrofit2.Response
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/** What `configure()` does with the release stored on the device. The device test covers the first lookup of a process. */
@Timeout(20, unit = TimeUnit.SECONDS)
class StoredReleaseStartTest : BaseContextTest() {

    @TempDir
    lateinit var filesDir: File

    private val readStarted = CountDownLatch(1)
    private val finishReading = CountDownLatch(1)

    @BeforeEach
    override fun setup() {
        super.setup()
        whenever(baseContext.filesDir).thenReturn(filesDir)
        storeRelease("v1")
        configure()
        awaitBundleTransitions()
    }

    @AfterEach
    override fun tearDown() {
        finishReading.countDown()
        awaitBundleTransitions()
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
        val api: Api = mock()
        val checked = CountDownLatch(1)
        var releaseOnDisk: Boolean? = null
        api.stub {
            onBlocking { getBundleInfo(any(), any()) } doSuspendableAnswer {
                releaseOnDisk = File(filesDir, "lingohub").exists()
                checked.countDown()
                Response.error(404, "".toResponseBody())
            }
        }
        whenever(sharedPreferences.getString(Preferences.BUNDLE_ID, null)).thenAnswer {
            readStarted.countDown()
            finishReading.await()
            "release-of-the-old-app"
        }
        whenever(sharedPreferences.getString(Preferences.APP_VERSION, null)).thenReturn("0.9")

        configure()
        LingoHub.api = api
        LingoHub.updater = Updater(BackgroundScope)
        LingoHub.update()

        readStarted.await()
        assertFalse(checked.await(200, TimeUnit.MILLISECONDS), "The check must wait")
        finishReading.countDown()
        assertTrue(checked.await(10, TimeUnit.SECONDS))
        assertEquals(false, releaseOnDisk)
        verify(sharedPreferencesEditor).remove(Preferences.BUNDLE_ID)
        assertNull(greeting())
    }

    private fun configure() = LingoHub.configure(baseContext, "test-api-key", Environment.TEST)

    private fun greeting() = LingoHub.getRepository(Locale.ENGLISH).getText("greeting")

    /** `configure()` looks at the installed release's metadata before it reads the release. */
    private fun holdTheNextRead() {
        whenever(sharedPreferences.getString(Preferences.BUNDLE_ID, null)).thenAnswer {
            readStarted.countDown()
            finishReading.await()
            null
        }
    }

    private fun storeRelease(version: String) {
        File(filesDir, "lingohub").mkdirs()
        File(filesDir, "lingohub/strings.json").writeText(
            """[{"iso":"en","items":[{"key":"greeting","type":"TEXT","value":"Hello $version"}]}]"""
        )
    }

    private object BackgroundScope : ICoroutineScope {
        override val coroutineContext: CoroutineContext = Dispatchers.Default

        override fun launch(block: suspend CoroutineScope.() -> Unit): Job =
            CoroutineScope(Dispatchers.Default).launch { block() }
    }
}
