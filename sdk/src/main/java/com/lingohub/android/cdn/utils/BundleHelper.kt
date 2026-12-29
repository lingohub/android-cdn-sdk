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
     * Re-reads the bundle from disk and returns whether it is served. If it can't be read, or doesn't fit into
     * the memory next to the bundle loaded so far, that one stays: giving it up first could leave the app without
     * any. The next app start tries the live bundle again, then without another one in memory. Suspends until the
     * new state is visible so callers can order "bundle refreshed" strictly before listener notification.
     */
    suspend fun refresh(): Boolean {
        val live = load(readBundle)
        if (live != null) {
            release = live
            deletePreviousBundle()
            return true
        }
        // The release loaded so far is the previous one, unless the app has just started
        if (release == null) release = load(readPreviousBundle)
        return false
    }

    /** A release that serves the language of the app: only then can it replace the one before. */
    private suspend fun load(read: suspend () -> List<Bundle>?): Release? = try {
        read()?.let { Release(it, languageMatcher, createRepository) }?.also { it.prepare(currentLocale()) }
    } catch (e: OutOfMemoryError) {
        LingoHubLogger.logger.onError("The LingoHub package is too large for the memory the app has left", e)
        null
    }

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
        fun prepare(locale: Locale) {
            matches[LanguageTag.of(locale)] = match(locale, createRepository)
        }

        fun repositoryFor(locale: Locale): IRepository? {
            val tag = LanguageTag.of(locale)
            return (matches[tag] ?: matches.getOrPut(tag) { match(locale, ::createRepositoryOrEmpty) }).repository
        }

        private fun match(locale: Locale, create: (Bundle) -> IRepository): Match {
            // computeIfAbsent: lookups on several threads must not build the same language at the same time
            val serving = languageMatcher.match(bundles, locale)
                .map { bundle -> repositories.computeIfAbsent(bundle.iso) { create(bundle) } }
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
