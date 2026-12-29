package com.lingohub.android.cdn.utils

import com.lingohub.android.cdn.core.LingoHub
import com.lingohub.android.cdn.data.IRepository
import com.lingohub.android.cdn.data.Repository
import com.lingohub.android.cdn.data.model.Bundle
import java.util.*
import java.util.concurrent.ConcurrentHashMap

internal class BundleHelper(
    private val readBundle: suspend () -> List<Bundle>? = { LingoHub.fileHelper.readBundle() },
    private val languageMatcher: LanguageMatcher = LanguageMatcher(),
    private val createRepository: (Bundle) -> IRepository = ::Repository
) {
    // The bundles and the repositories built from them are replaced as one
    // unit: a lookup racing a refresh resolves against a single release and
    // can never cache a repository of the old release after the new one is live.
    @Volatile
    private var release: Release? = null

    /**
     * Re-reads the bundle from disk and returns whether there is one to serve. Suspends until the new state is
     * visible so callers can order "bundle refreshed" strictly before listener notification.
     */
    suspend fun refresh(): Boolean {
        release = try {
            loadRelease()
        } catch (e: OutOfMemoryError) {
            if (release == null) tooLarge(e) else loadWithoutPreviousRelease(e)
        }
        return release != null
    }

    /** The previous release takes up memory until the new one is read. Without it the new one may fit. */
    private suspend fun loadWithoutPreviousRelease(cause: OutOfMemoryError): Release? {
        LingoHubLogger.warn(cause) { "Not enough memory for the LingoHub package, reading it without the previous one" }
        release = null
        return try {
            loadRelease()
        } catch (e: OutOfMemoryError) {
            tooLarge(e)
        }
    }

    private fun tooLarge(cause: OutOfMemoryError): Release? {
        LingoHubLogger.logger.onError("The LingoHub package is too large for the memory of the app", cause)
        return null
    }

    private suspend fun loadRelease() = readBundle()?.let { Release(it, languageMatcher, createRepository) }

    /** Null until a release is loaded or when it has no bundle for the language. */
    fun repositoryForLocale(locale: Locale): IRepository? = release?.repositoryFor(locale)

    private class Release(
        private val bundles: List<Bundle>,
        private val languageMatcher: LanguageMatcher,
        private val createRepository: (Bundle) -> IRepository
    ) {
        // By language, script and region: a locale can also carry the user's calendar or number preferences.
        private val matches = ConcurrentHashMap<LanguageTag, Match>()

        fun repositoryFor(locale: Locale): IRepository? {
            val tag = LanguageTag.of(locale)
            return (matches[tag] ?: matches.getOrPut(tag) { match(locale) }).repository
        }

        /**
         * One repository over all bundles that serve the locale, best match first: a key takes the first
         * bundle that has a text for it, so what `pt-BR` doesn't translate comes from `pt`.
         */
        private fun match(locale: Locale): Match {
            val serving = languageMatcher.match(bundles, locale)
            return Match(
                when (serving.size) {
                    0 -> null
                    1 -> createRepositoryOrEmpty(serving.single())
                    else -> createRepositoryOrEmpty(Bundle(serving.first().iso, serving.flatMap { it.items }))
                }
            )
        }

        /** The app shows its packaged strings in a language whose texts don't fit into the memory either. */
        private fun createRepositoryOrEmpty(bundle: Bundle): IRepository = try {
            createRepository(bundle)
        } catch (e: OutOfMemoryError) {
            LingoHubLogger.logger.onError("Not enough memory for the texts of '${bundle.iso}', showing the packaged ones", e)
            object : IRepository {}
        }
    }

    /** What a locale is served with, remembered also when that is nothing. */
    private class Match(val repository: IRepository?)
}
