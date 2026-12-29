package com.lingohub.android.cdn.utils

import com.lingohub.android.cdn.core.LingoHub
import com.lingohub.android.cdn.core.LocaleProvider
import com.lingohub.android.cdn.data.IRepository
import com.lingohub.android.cdn.data.Repository
import com.lingohub.android.cdn.data.model.Bundle
import java.util.*
import java.util.concurrent.ConcurrentHashMap

internal class BundleHelper(
    private val readBundle: suspend () -> List<Bundle>? = { LingoHub.fileHelper.readBundle() },
    private val languageMatcher: LanguageMatcher = LanguageMatcher(),
    private val readPreviousBundle: suspend () -> List<Bundle>? = { LingoHub.fileHelper.readPreviousBundle() },
    private val deletePreviousBundle: suspend () -> Unit = { LingoHub.fileHelper.deletePreviousBundle() },
    private val createRepository: (Bundle) -> IRepository = ::Repository,
    private val currentLocale: () -> Locale = { LocaleProvider.currentLocale }
) {
    // The bundles and the repositories built from them are replaced as one
    // unit: a lookup racing a refresh resolves against a single release and
    // can never cache a repository of the old release after the new one is live.
    @Volatile
    private var release: Release? = null

    /**
     * Re-reads the bundle from disk and returns whether it is served. If it can't be read, or the texts in the
     * language of the app don't fit into the memory, the previous bundle is served, and the next app start tries
     * the live one again: it may have more memory left. Suspends until the new state is visible so callers can
     * order "bundle refreshed" strictly before listener notification.
     *
     * @param replacesLoaded whether the disk has another release than the one loaded. That one then makes room
     *   if the memory isn't enough for both, and lookups return the packaged strings until the next one is read.
     *   Otherwise the loaded one stays: reading the same release again gains nothing.
     */
    suspend fun refresh(replacesLoaded: Boolean): Boolean {
        val live = load(replacesLoaded, readBundle)
        if (live != null) {
            release = live
            deletePreviousBundle()
            return true
        }
        // The release loaded so far is the previous one, unless it had to make room or the app has just started
        if (release == null) release = load(replacesLoaded, readPreviousBundle)
        return false
    }

    private suspend fun load(replacesLoaded: Boolean, read: suspend () -> List<Bundle>?): Release? = try {
        toRelease(read())
    } catch (e: OutOfMemoryError) {
        if (release != null && replacesLoaded) loadWithoutLoadedRelease(read, e) else tooLarge(e)
    }

    /** The release loaded so far takes up memory until the next one is read. Without it the next one may fit. */
    private suspend fun loadWithoutLoadedRelease(read: suspend () -> List<Bundle>?, cause: OutOfMemoryError): Release? {
        LingoHubLogger.warn(cause) { "Not enough memory for the LingoHub package, reading it without the loaded one" }
        release = null
        return try {
            toRelease(read())
        } catch (e: OutOfMemoryError) {
            tooLarge(e)
        }
    }

    private fun tooLarge(cause: OutOfMemoryError): Release? {
        LingoHubLogger.logger.onError("The LingoHub package is too large for the memory the app has left", cause)
        return null
    }

    /** A release that serves the language of the app: only then can it replace the one before. */
    private fun toRelease(bundles: List<Bundle>?) =
        bundles?.let { Release(it, languageMatcher, createRepository) }?.also { it.prepare(currentLocale()) }

    /** Null until a release is loaded or when it has no bundle for the language. */
    fun repositoryForLocale(locale: Locale): IRepository? = release?.repositoryFor(locale)

    private class Release(
        private val bundles: List<Bundle>,
        private val languageMatcher: LanguageMatcher,
        private val createRepository: (Bundle) -> IRepository
    ) {
        // By language, script and region: a locale can also carry the user's calendar or number preferences.
        private val matches = ConcurrentHashMap<LanguageTag, Match>()

        // By the language of the bundle, of which a release has one each: `en` serves `en-US` and `en-GB`.
        private val repositories = ConcurrentHashMap<String, IRepository>()

        /** Builds what the lookups in a language need. Throws an [OutOfMemoryError] when that doesn't fit into the memory. */
        fun prepare(locale: Locale) = languageMatcher.match(bundles, locale).forEach { bundle ->
            repositories.computeIfAbsent(bundle.iso) { createRepository(bundle) }
        }

        fun repositoryFor(locale: Locale): IRepository? {
            val tag = LanguageTag.of(locale)
            return (matches[tag] ?: matches.getOrPut(tag) { match(locale) }).repository
        }

        private fun match(locale: Locale): Match {
            // computeIfAbsent: lookups on several threads must not build the same language at the same time
            val serving = languageMatcher.match(bundles, locale)
                .map { bundle -> repositories.computeIfAbsent(bundle.iso) { createRepositoryOrEmpty(bundle) } }
            return Match(if (serving.size > 1) LanguageChain(serving) else serving.singleOrNull())
        }

        /** The app shows its packaged strings in a language whose texts don't fit into the memory either. */
        private fun createRepositoryOrEmpty(bundle: Bundle): IRepository = try {
            createRepository(bundle)
        } catch (e: OutOfMemoryError) {
            LingoHubLogger.logger.onError("Not enough memory for the texts of '${bundle.iso}', showing the packaged ones", e)
            object : IRepository {}
        }
    }

    /**
     * The languages that serve a locale, best match first: a key takes the first one that has a text for it, so
     * what `pt-BR` doesn't translate comes from `pt`.
     */
    private class LanguageChain(private val languages: List<IRepository>) : IRepository {
        override fun getText(key: String) = languages.firstNotNullOfOrNull { it.getText(key) }
        override fun getPlural(key: String, quantityString: String) =
            languages.firstNotNullOfOrNull { it.getPlural(key, quantityString) }
        override fun getTextArray(key: String) = languages.firstNotNullOfOrNull { it.getTextArray(key) }
    }

    /** What a locale is served with, remembered also when that is nothing. */
    private class Match(val repository: IRepository?)
}
