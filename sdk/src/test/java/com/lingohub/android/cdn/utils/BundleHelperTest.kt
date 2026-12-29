package com.lingohub.android.cdn.utils

import com.lingohub.android.cdn.data.IFileHelper
import com.lingohub.android.cdn.data.IRepository
import com.lingohub.android.cdn.data.Repository
import com.lingohub.android.cdn.data.model.Bundle
import com.lingohub.android.cdn.data.model.Item
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mockito.kotlin.mock
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class BundleHelperTest {
    // What the bundle directory on disk holds.
    @Volatile
    private var bundlesOnDisk: List<Bundle>? = null
    private var previousBundlesOnDisk: List<Bundle>? = null
    private val bundleHelper = createBundleHelper()

    private fun createBundleHelper(
        readBundle: suspend () -> List<Bundle>? = { bundlesOnDisk },
        // No release here has it, so that the lookups of a test build what they need
        currentLocale: Locale = Locale.JAPANESE,
        languageMatcher: LanguageMatcher = LanguageMatcher(LanguageMatcherTest::likelySubtags),
        createRepository: (Bundle) -> IRepository = ::Repository
    ): BundleHelper {
        val readLiveBundle = readBundle
        val files = object : IFileHelper by mock() {
            override suspend fun readBundle() = readLiveBundle()
            override suspend fun readPreviousBundle() = previousBundlesOnDisk
            override suspend fun deletePreviousBundle() {
                previousBundlesOnDisk = null
            }
        }
        return BundleHelper({ files }, languageMatcher, createRepository, currentLocale = { currentLocale })
    }

    @Test
    fun `no release is served before the first refresh`() {
        assertNull(bundleHelper.repositoryForLocale(Locale.ENGLISH))
    }

    @Test
    fun `serves the refreshed release and reuses its repository`() = runBlocking {
        bundlesOnDisk = release("en", "v1")
        bundleHelper.refresh()

        val repository = bundleHelper.repositoryForLocale(Locale.US)
        assertEquals("Hello v1", repository?.getText(GREETING))
        assertSame(repository, bundleHelper.repositoryForLocale(Locale.US))
    }

    @Test
    fun `a refresh replaces repositories built from the previous release`() = runBlocking {
        bundlesOnDisk = release("en", "v1")
        bundleHelper.refresh()
        bundleHelper.repositoryForLocale(Locale.ENGLISH)

        bundlesOnDisk = release("en", "v2")
        bundleHelper.refresh()

        assertEquals("Hello v2", bundleHelper.repositoryForLocale(Locale.ENGLISH)?.getText(GREETING))
    }

    @Test
    fun `a release that doesn't fit next to the loaded one waits for the next app start`() = runBlocking {
        val releaseServed = mutableListOf<Boolean>()
        lateinit var helper: BundleHelper
        helper = createBundleHelper(readBundle = {
            val served = helper.repositoryForLocale(Locale.ENGLISH) != null
            releaseServed += served
            if (served) throw OutOfMemoryError() else bundlesOnDisk
        })
        bundlesOnDisk = release("en", "v1")
        helper.refresh()

        previousBundlesOnDisk = bundlesOnDisk
        bundlesOnDisk = release("en", "v2")
        assertFalse(helper.refresh())
        assertEquals("Hello v1", helper.repositoryForLocale(Locale.ENGLISH)?.getText(GREETING))
        assertEquals(listOf(false, true), releaseServed, "the loaded release is never given up")

        val afterRestart = createBundleHelper()
        assertTrue(afterRestart.refresh())
        assertEquals("Hello v2", afterRestart.repositoryForLocale(Locale.ENGLISH)?.getText(GREETING))
    }

    @Test
    fun `the first lookup in the language of the app has nothing left to build`() = runBlocking {
        var matched = 0
        val helper = createBundleHelper(currentLocale = Locale.US, languageMatcher = LanguageMatcher { matched++; LanguageMatcherTest.likelySubtags(it) })
        bundlesOnDisk = release("en", "v1")
        helper.refresh()
        val matchedByRefresh = matched

        assertEquals("Hello v1", helper.repositoryForLocale(Locale.US)?.getText(GREETING))
        assertEquals(matchedByRefresh, matched)
    }

    @Test
    fun `a release that is too large for the memory leaves the previous one`() = runBlocking {
        var reads = 0
        val helper = createBundleHelper(readBundle = { reads++; bundlesOnDisk ?: throw OutOfMemoryError() })
        bundlesOnDisk = release("en", "v1")
        helper.refresh()

        // An update activates a release that is too large
        previousBundlesOnDisk = bundlesOnDisk
        bundlesOnDisk = null
        assertFalse(helper.refresh())
        assertEquals("Hello v1", helper.repositoryForLocale(Locale.ENGLISH)?.getText(GREETING))
        assertEquals(2, reads)
        assertNotNull(previousBundlesOnDisk, "the next app start needs it")

        // The next one fits
        bundlesOnDisk = release("en", "v3")
        assertTrue(helper.refresh())
        assertEquals("Hello v3", helper.repositoryForLocale(Locale.ENGLISH)?.getText(GREETING))
        assertNull(previousBundlesOnDisk)
    }

    @Test
    fun `reading the same release again never gives up the loaded one`() = runBlocking {
        val releaseServed = mutableListOf<Boolean>()
        lateinit var helper: BundleHelper
        helper = createBundleHelper(readBundle = {
            val served = helper.repositoryForLocale(Locale.ENGLISH) != null
            releaseServed += served
            if (served) throw OutOfMemoryError() else bundlesOnDisk
        })
        bundlesOnDisk = release("en", "v1")
        helper.refresh()

        // The app configures the SDK again
        assertFalse(helper.refresh())

        assertEquals("Hello v1", helper.repositoryForLocale(Locale.ENGLISH)?.getText(GREETING))
        assertEquals(listOf(false, true), releaseServed)
    }

    @Test
    fun `a release with too many texts in the language of the app leaves the previous one`() = runBlocking {
        val helper = createBundleHelper(currentLocale = Locale.US) { bundle ->
            if (bundle.items.single().value == "Hello v2") throw OutOfMemoryError() else Repository(bundle)
        }
        bundlesOnDisk = release("en", "v1")
        helper.refresh()

        previousBundlesOnDisk = bundlesOnDisk
        bundlesOnDisk = release("en", "v2")
        assertFalse(helper.refresh())

        assertEquals("Hello v1", helper.repositoryForLocale(Locale.ENGLISH)?.getText(GREETING))
        assertNotNull(previousBundlesOnDisk, "the next app start needs it")
    }

    @Test
    fun `an app that starts with a release too large for the memory serves the previous one`() = runBlocking {
        var reads = 0
        val helper = createBundleHelper(readBundle = { reads++; throw OutOfMemoryError() })
        previousBundlesOnDisk = release("en", "v1")

        assertFalse(helper.refresh())

        assertEquals("Hello v1", helper.repositoryForLocale(Locale.ENGLISH)?.getText(GREETING))
        assertEquals(1, reads, "nothing loaded that a second attempt could do without")
    }

    @Test
    fun `without a previous release, one that is too large leaves the packaged strings`() = runBlocking {
        val helper = createBundleHelper(readBundle = { throw OutOfMemoryError() })

        assertFalse(helper.refresh())

        assertNull(helper.repositoryForLocale(Locale.ENGLISH))
    }

    @Test
    fun `a release that can't be read leaves the loaded one`() = runBlocking {
        bundlesOnDisk = release("en", "v1")
        bundleHelper.refresh()

        bundlesOnDisk = null

        assertFalse(bundleHelper.refresh())
        assertEquals("Hello v1", bundleHelper.repositoryForLocale(Locale.ENGLISH)?.getText(GREETING))
    }

    @Test
    fun `a language whose texts don't fit into the memory shows the packaged strings`() = runBlocking {
        var attempts = 0
        val helper = createBundleHelper(createRepository = {
            attempts++
            throw OutOfMemoryError()
        })
        bundlesOnDisk = release("en", "v1")
        helper.refresh()

        repeat(2) { assertNull(helper.repositoryForLocale(Locale.ENGLISH)?.getText(GREETING)) }
        assertEquals(1, attempts)
    }

    @Test
    fun `a regional language that doesn't fit into the memory leaves the general one`() = runBlocking {
        val helper = createBundleHelper(createRepository = { if (it.iso == "pt-BR") throw OutOfMemoryError() else Repository(it) })
        bundlesOnDisk = release("pt", "pt") + release("pt-BR", "pt-BR")
        helper.refresh()

        assertEquals("Hello pt", helper.repositoryForLocale(Locale.forLanguageTag("pt-BR"))?.getText(GREETING))
    }

    @Test
    @Timeout(10, unit = TimeUnit.SECONDS)
    fun `lookups on several threads build a language once`() = runBlocking {
        val built = AtomicInteger()
        val lookingUp = CountDownLatch(READERS)
        val helper = createBundleHelper { bundle ->
            built.incrementAndGet()
            // Leaves the other threads the time to get here as well
            lookingUp.await()
            Thread.sleep(100)
            Repository(bundle)
        }
        bundlesOnDisk = release("en", "v1")
        helper.refresh()

        val texts = Collections.synchronizedList(mutableListOf<CharSequence?>())
        listOf("en", "en-US", "en-GB", "en-AU").map { tag ->
            thread {
                lookingUp.countDown()
                texts += helper.repositoryForLocale(Locale.forLanguageTag(tag))?.getText(GREETING)
            }
        }.forEach { it.join() }

        assertEquals(1, built.get())
        assertEquals(List<CharSequence?>(READERS) { "Hello v1" }, texts.toList())
    }

    @Test
    fun `serving several languages takes no more memory than each of them`() = runBlocking {
        val built = mutableListOf<String>()
        val helper = createBundleHelper(createRepository = { built += it.iso; Repository(it) })
        bundlesOnDisk = release("pt", "pt") + release("pt-BR", "pt-BR") + release("pt-PT", "pt-PT")
        helper.refresh()

        for (locale in listOf("pt-BR", "pt-PT", "pt", "pt-AO")) helper.repositoryForLocale(Locale.forLanguageTag(locale))?.getText(GREETING)

        assertEquals(listOf("pt", "pt-BR", "pt-PT"), built.sorted())
    }

    @Test
    fun `a language without a bundle has no repository`() = runBlocking {
        bundlesOnDisk = release("de", "v1")
        bundleHelper.refresh()

        assertNull(bundleHelper.repositoryForLocale(Locale.ENGLISH))
    }

    @Test
    fun `a key without a text in the region comes from the general language`() = runBlocking {
        bundlesOnDisk = listOf(
            Bundle("pt", listOf(text(GREETING, "Olá"), text("bye", "Adeus"), plural("trips_one"), plural("trips_other"), array("days", "seg", "ter"))),
            Bundle("pt-rBR", listOf(text(GREETING, "Oi"), text("bye", ""), array("sizes", "P", "G")))
        )
        bundleHelper.refresh()

        val repository = bundleHelper.repositoryForLocale(Locale.forLanguageTag("pt-BR"))
        assertEquals("Oi", repository?.getText(GREETING))
        assertEquals("Adeus", repository?.getText("bye"))
        assertEquals("trips_other", repository?.getPlural("trips", "other"))
        assertEquals(listOf("seg", "ter"), repository?.getTextArray("days")?.toList())
        assertEquals(listOf("P", "G"), repository?.getTextArray("sizes")?.toList())
        assertNull(repository?.getText("unknown"))

        assertEquals("Olá", bundleHelper.repositoryForLocale(Locale.forLanguageTag("pt-PT"))?.getText(GREETING))
    }

    @Test
    fun `a plural of the region comes first, also where the release has it as a plain text`() = runBlocking {
        bundlesOnDisk = listOf(
            Bundle("pt", listOf(plural("trips_one"), plural("trips_other"))),
            Bundle("pt-BR", listOf(text("trips_one", "uma viagem")))
        )
        bundleHelper.refresh()

        val repository = bundleHelper.repositoryForLocale(Locale.forLanguageTag("pt-BR"))
        assertEquals("uma viagem", repository?.getPlural("trips", "one"))
        assertEquals("trips_other", repository?.getPlural("trips", "other"))
        assertNull(repository?.getPlural("trips", "many"))
    }

    @Test
    fun `locales that differ only in user preferences share a repository`() = runBlocking {
        bundlesOnDisk = release("en", "v1")
        bundleHelper.refresh()

        assertSame(
            bundleHelper.repositoryForLocale(Locale.forLanguageTag("en-US")),
            bundleHelper.repositoryForLocale(Locale.forLanguageTag("en-US-u-fw-mon"))
        )
    }

    @Test
    @Timeout(10, unit = TimeUnit.SECONDS)
    fun `a repository still being built from the previous release is not served after a refresh`() = runBlocking {
        val building = CountDownLatch(1)
        val finishBuilding = CountDownLatch(1)
        val helper = createBundleHelper { bundle ->
            if (bundle.items.single().value == "Hello v1") {
                building.countDown()
                finishBuilding.await(5, TimeUnit.SECONDS)
            }
            Repository(bundle)
        }
        bundlesOnDisk = release("en", "v1")
        helper.refresh()

        // A lookup builds its repository from v1 and completes only after v2 is live.
        val slowLookup = thread { helper.repositoryForLocale(Locale.ENGLISH) }
        building.await()
        bundlesOnDisk = release("en", "v2")
        helper.refresh()
        finishBuilding.countDown()
        slowLookup.join()

        assertEquals("Hello v2", helper.repositoryForLocale(Locale.ENGLISH)?.getText(GREETING))
    }

    @Test
    fun `lookups racing refreshes never outlive the release they were built from`() = runBlocking {
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        val readersStarted = CountDownLatch(READERS)
        val reads = AtomicInteger()
        val running = AtomicBoolean(true)
        val readers = List(READERS) {
            thread {
                readersStarted.countDown()
                try {
                    while (running.get()) {
                        bundleHelper.repositoryForLocale(Locale.ENGLISH)?.getText(GREETING)
                        reads.incrementAndGet()
                    }
                } catch (e: Throwable) {
                    failures += e
                }
            }
        }
        readersStarted.await()
        val readsBeforeRefreshes = reads.get()

        try {
            repeat(200) { version ->
                bundlesOnDisk = release("en", "v$version")
                bundleHelper.refresh()
                // Readers keep building repositories concurrently; none of them
                // may leak an older release into lookups after the refresh.
                assertEquals("Hello v$version", bundleHelper.repositoryForLocale(Locale.ENGLISH)?.getText(GREETING))
            }
        } finally {
            running.set(false)
            readers.forEach { it.join() }
        }
        assertEquals(emptyList<Throwable>(), failures)
        assertTrue(reads.get() > readsBeforeRefreshes, "the readers looked up nothing while releases changed")
    }

    private fun text(key: String, value: String) = Item(key = key, type = "TEXT", value = value)
    private fun plural(key: String) = Item(key = key, type = "PLURAL", value = key)
    private fun array(key: String, vararg values: String) = Item(key = key, type = "ARRAY", valueArray = values.toList())

    private fun release(language: String, version: String) =
        listOf(Bundle(language, listOf(Item(key = GREETING, type = "TEXT", value = "Hello $version"))))

    private companion object {
        const val GREETING = "greeting"
        const val READERS = 4
    }
}
