package com.lingohub.android.cdn.utils

import android.icu.util.ULocale
import com.lingohub.android.cdn.data.model.Bundle
import java.util.Locale

/**
 * A language the way releases and devices name it: `pt-BR`, `pt_BR` and Android's folder names `pt-rBR` and
 * `b+pt+BR` are the same one. [script] and [region] are empty when the name doesn't say.
 */
internal data class LanguageTag(val language: String, val script: String = "", val region: String = "") {

    companion object {
        // Java and older Android versions keep the retired codes; Android also treats Tagalog and Filipino,
        // and ICU Norwegian and Norwegian Bokmål, as one language.
        private val currentCodes = mapOf("iw" to "he", "in" to "id", "ji" to "yi", "tl" to "fil", "no" to "nb")
        private val separators = Regex("[-_+]")

        fun of(locale: Locale) = of(locale.language, locale.script, locale.country)

        fun parse(code: String): LanguageTag {
            // A single letter starts an extension, such as the numbers in "zh-Hant-TW-u-nu-hans"
            val parts = code.removePrefix("b+").split(separators).takeWhile { it.length != 1 }
            var script = ""
            var region = ""
            for (part in parts.drop(1)) {
                when {
                    part.length == 4 && part.all { it.isLetter() } -> script = part
                    part.length == 3 && part.all { it.isDigit() } -> region = part
                    part.length == 2 && part.all { it.isLetter() } -> region = part
                    // Android's folder names mark the region with an r
                    part.length == 3 && part.startsWith("r", ignoreCase = true) -> region = part.drop(1)
                }
            }
            return of(parts.firstOrNull().orEmpty(), script, region)
        }

        private fun of(language: String, script: String, region: String): LanguageTag {
            val code = language.lowercase(Locale.ROOT)
            return LanguageTag(
                currentCodes[code] ?: code,
                script.lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) },
                region.uppercase(Locale.ROOT)
            )
        }
    }
}

/**
 * Picks the languages of a release that serve a locale, like Android does for the strings packaged in the app:
 * the exact language and region, then the general language, then another region of the same language. Never
 * another script: Simplified Chinese doesn't stand in for Traditional Chinese.
 */
internal class LanguageMatcher(private val likelySubtags: (LanguageTag) -> LanguageTag = ::icuLikelySubtags) {

    /** The bundles that serve [locale], best match first. */
    fun match(bundles: List<Bundle>, locale: Locale): List<Bundle> {
        val requested = LanguageTag.of(locale)
        val script = scriptOf(requested)
        return bundles
            .map { it to LanguageTag.parse(it.iso) }
            .filter { (_, tag) -> tag.language == requested.language && scriptOf(tag) == script }
            .sortedBy { (_, tag) -> distance(requested, tag) }
            .map { (bundle, _) -> bundle }
    }

    private fun scriptOf(tag: LanguageTag) = tag.script.ifEmpty { likelySubtags(tag).script }

    private fun distance(requested: LanguageTag, candidate: LanguageTag): Int {
        val group = regionGroup(requested)
        return when {
            candidate.region == requested.region -> 0
            // The region es-MX belongs to, unlike the others a language of its own in Android and LingoHub
            group == LATIN_AMERICA && candidate.region in latinAmericaCodes -> 1
            candidate.region.isEmpty() -> 2
            candidate.region == group -> 3
            group != null && regionGroup(candidate) == group -> 4
            candidate.region == likelySubtags(LanguageTag(requested.language, requested.script)).region -> 5
            else -> 6
        }
    }

    /** The region whose variant the speakers in [tag]'s region are used to, for languages with several. */
    private fun regionGroup(tag: LanguageTag): String? = when {
        tag.region.isEmpty() -> null
        tag.language == "es" -> if (tag.region in latinAmerica || tag.region in latinAmericaCodes) LATIN_AMERICA else "ES"
        tag.language == "pt" -> if (tag.region == "BR") "BR" else "PT"
        tag.language == "en" -> if (tag.region in usEnglish) "US" else "GB"
        tag.language == "zh" && tag.region == "MO" -> "HK"
        else -> null
    }

    private companion object {
        const val LATIN_AMERICA = "419"

        // LingoHub offers Latin American Spanish as es-419 and as es-LA.
        val latinAmericaCodes = setOf(LATIN_AMERICA, "LA")

        // The regions CLDR derives from es-419, and those that use US English.
        val latinAmerica = setOf(
            "AR", "BO", "BR", "BZ", "CL", "CO", "CR", "CU", "DO", "EC", "GT", "HN", "MX", "NI", "PA", "PE", "PR",
            "PY", "SV", "US", "UY", "VE"
        )
        val usEnglish = setOf("AS", "GU", "MH", "MP", "PH", "PR", "UM", "US", "VI")
    }
}

/** Adds what a language name leaves open from Android's own locale data: `zh-TW` is written in `Hant`, `pt` spoken in `BR`. */
private fun icuLikelySubtags(tag: LanguageTag): LanguageTag {
    val name = listOf(tag.language, tag.script, tag.region).filter { it.isNotEmpty() }.joinToString("_")
    // Null in an app's local unit tests, which run without Android's classes
    val likely: ULocale = ULocale.addLikelySubtags(ULocale(name)) ?: return tag
    return LanguageTag(tag.language, likely.script.orEmpty(), likely.country.orEmpty())
}
