package com.lingohub.android.cdn.utils

import com.lingohub.android.cdn.data.Repository
import com.lingohub.android.cdn.data.model.Bundle
import com.lingohub.android.cdn.data.model.Item
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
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
    private val languageMatcher = LanguageMatcher(LanguageMatcherTest::likelySubtags)
    private val bundleHelper = BundleHelper({ bundlesOnDisk }, languageMatcher)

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
    fun `a release that doesn't fit next to the previous one is read again without it`() = runBlocking {
        val previousReleaseServed = mutableListOf<Boolean>()
        lateinit var helper: BundleHelper
        helper = BundleHelper(languageMatcher = languageMatcher, readBundle = {
            val served = helper.repositoryForLocale(Locale.ENGLISH) != null
            previousReleaseServed += served
            if (served) throw OutOfMemoryError() else bundlesOnDisk
        })
        bundlesOnDisk = release("en", "v1")
        helper.refresh()

        bundlesOnDisk = release("en", "v2")

        assertTrue(helper.refresh())
        assertEquals("Hello v2", helper.repositoryForLocale(Locale.ENGLISH)?.getText(GREETING))
        assertEquals(listOf(false, true, false), previousReleaseServed)
    }

    @Test
    fun `a release that is too large for the memory leaves the packaged strings`() = runBlocking {
        var tooLarge = false
        var reads = 0
        val helper = BundleHelper(languageMatcher = languageMatcher, readBundle = { reads++; if (tooLarge) throw OutOfMemoryError() else bundlesOnDisk })
        bundlesOnDisk = release("en", "v1")
        helper.refresh()

        tooLarge = true
        assertFalse(helper.refresh())
        assertNull(helper.repositoryForLocale(Locale.ENGLISH))
        assertEquals(3, reads)

        // Without a previous release a second attempt would end the same way.
        assertFalse(helper.refresh())
        assertEquals(4, reads)
    }

    @Test
    fun `a language whose texts don't fit into the memory shows the packaged strings`() = runBlocking {
        var attempts = 0
        val helper = BundleHelper(languageMatcher = languageMatcher, readBundle = { bundlesOnDisk }, createRepository = {
            attempts++
            throw OutOfMemoryError()
        })
        bundlesOnDisk = release("en", "v1")
        helper.refresh()

        repeat(2) { assertNull(helper.repositoryForLocale(Locale.ENGLISH)?.getText(GREETING)) }
        assertEquals(1, attempts)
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
        val helper = BundleHelper({ bundlesOnDisk }, languageMatcher) { bundle ->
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
