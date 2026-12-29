package com.lingohub.android.cdn.utils

import com.lingohub.android.cdn.data.model.Bundle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.util.Locale

/** The order of the languages. The device tests check it with Android's own locale data. */
class LanguageMatcherTest {

    private val matcher = LanguageMatcher(::likelySubtags)

    @ParameterizedTest
    @CsvSource(
        "pt-BR, pt, '', BR",
        "pt_BR, pt, '', BR",
        "pt-rBR, pt, '', BR",
        "b+pt+BR, pt, '', BR",
        "PT-br, pt, '', BR",
        "zh-Hant-TW, zh, Hant, TW",
        "b+sr+Latn, sr, Latn, ''",
        "es-419, es, '', 419",
        "b+es+419, es, '', 419",
        "iw, he, '', ''",
        "in-rID, id, '', ID",
        "ji, yi, '', ''",
        "tl, fil, '', ''",
        "no-NO, nb, '', NO",
        "ro, ro, '', ''",
        "ro-rRO, ro, '', RO",
        // What follows a single letter are preferences of the user, not a script or region
        "zh-Hant-TW-u-nu-hans, zh, Hant, TW",
        "de-u-co-phonebk, de, '', ''",
        "en-US-x-gb, en, '', US",
        "'', '', '', ''"
    )
    fun `reads every way to name a language`(code: String, language: String, script: String, region: String) {
        assertEquals(LanguageTag(language, script, region), LanguageTag.parse(code))
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            // The exact language and region, then the general language, then another region
            "pt-BR | pt pt-PT pt-BR | pt-BR pt pt-PT",
            "pt-BR | de pt-rBR | pt-rBR",
            "pt-PT | pt-BR pt | pt pt-BR",
            "de-AT | de-CH de en | de de-CH",
            "de-AT | de | de",
            "de | de-CH de-AT de | de de-CH de-AT",
            // Without a region, the one most speakers live in comes before the others
            "pt | pt-PT pt-BR | pt-BR pt-PT",
            "en | en-GB en-US | en-US en-GB",
            // The closest other region first
            "es-MX | es es-ES es-419 | es-419 es es-ES",
            "es-MX | es-ES es-AR es-LA | es-LA es-AR es-ES",
            "es-ES | es-MX es-419 es | es es-MX es-419",
            "pt-AO | pt-BR pt-PT | pt-PT pt-BR",
            "en-AU | en-US en-NZ en-GB | en-GB en-NZ en-US",
            "en-PR | en-GB en-US | en-US en-GB",
            // Old and new language codes
            "he-IL | iw | iw",
            "iw-IL | he | he",
            "in-ID | id | id",
            "in-ID | in id | in id",
            "id-ID | in id | in id",
            "nb-NO | no | no",
            // Never another script
            "zh-TW | zh zh-Hans zh-CN | ''",
            "zh-Hant-TW | zh-CN zh-HK zh-Hant | zh-Hant zh-HK",
            "zh-Hant-TW-u-nu-hans | zh-CN zh-TW | zh-TW",
            "zh-Hant-MO | zh-TW zh-HK | zh-HK zh-TW",
            "zh-Hans-SG | zh-TW zh-CN zh | zh zh-CN",
            "zh-CN | zh-TW zh-Hans | zh-Hans",
            "sr-Latn-RS | sr sr-Latn sr-RS | sr-Latn",
            // Nothing for another language
            "fr-FR | de en pt-BR english | ''"
        ]
    )
    fun `serves a locale in Android's order`(locale: String, release: String, expected: String) {
        val served = matcher.match(release.split(' ').map { Bundle(it, emptyList()) }, Locale.forLanguageTag(locale))

        assertEquals(expected, served.joinToString(" ") { it.iso })
    }

    @Test
    fun `a language without locale data still matches itself`() {
        val served = matcher.match(listOf(Bundle("tlh", emptyList())), Locale("tlh"))

        assertEquals(listOf("tlh"), served.map { it.iso })
    }

    companion object {
        // Android's locale data for the languages above.
        internal fun likelySubtags(tag: LanguageTag): LanguageTag = when (tag.language) {
            "zh" -> if (tag.region in setOf("TW", "HK", "MO")) tag.copy(script = "Hant") else tag.copy(script = "Hans", region = "CN")
            "sr" -> tag.copy(script = "Cyrl", region = "RS")
            "pt" -> tag.copy(script = "Latn", region = tag.region.ifEmpty { "BR" })
            "en" -> tag.copy(script = "Latn", region = tag.region.ifEmpty { "US" })
            "es", "de", "fr", "nb", "id" -> tag.copy(script = "Latn", region = tag.region.ifEmpty { tag.language.uppercase() })
            "he" -> tag.copy(script = "Hebr", region = "IL")
            else -> tag
        }
    }
}
