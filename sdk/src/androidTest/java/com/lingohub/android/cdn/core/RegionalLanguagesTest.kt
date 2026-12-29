package com.lingohub.android.cdn.core

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lingohub.android.cdn.data.model.Bundle
import com.lingohub.android.cdn.test.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/** Which language of a release a device gets, with the locale data and language codes of the Android version. */
@RunWith(AndroidJUnit4::class)
class RegionalLanguagesTest {

    private val application = ApplicationProvider.getApplicationContext<TestApplication>()

    @After
    fun backToEnglish() = LingoHub.setLocale(Locale.ENGLISH)

    @Test
    fun aRegionalLanguageIsServedHoweverTheReleaseNamesIt() {
        for (name in listOf("pt-BR", "pt_BR", "pt-rBR", "b+pt+BR")) assertServed("pt-BR", name, name)
    }

    @Test
    fun retiredLanguageCodesNameTheSameLanguage() {
        assertServed("he-IL", "he", "he")
        assertServed("he-IL", "iw", "iw")
        assertServed("id-ID", "id", "id")
        assertServed("id-ID", "in", "in")
        assertServed("fil-PH", "tl", "tl")
        assertServed("nb-NO", "no", "no")
    }

    @Test
    fun theClosestLanguageOfTheReleaseIsServed() {
        assertServed("pt-BR", "pt-BR", "pt", "pt-PT", "pt-BR")
        assertServed("pt-PT", "pt", "pt-BR", "pt")
        assertServed("pt", "pt-BR", "pt-PT", "pt-BR")
        assertServed("en-GB", "en-US", "en-US")
        assertServed("es-MX", "es-419", "es", "es-419")
        assertServed("de-AT", "de", "de")
    }

    @Test
    fun scriptsAreNeverMixed() {
        assertServed("zh-Hant-TW", "zh-TW", "zh", "zh-CN", "zh-TW")
        assertServed("zh-TW", "zh-Hant", "zh-Hans", "zh-Hant")
        assertServed("zh-Hant-HK", "zh-rTW", "zh", "zh-rTW")
        assertServed("zh-Hans-CN", "zh", "zh-TW", "zh")
        assertServed("sr-Latn-RS", "sr-Latn", "sr", "sr-Latn")
        assertServed("sr-ME", "sr-Latn", "sr", "sr-Latn")
        assertServed("zh-Hant-TW", null, "zh", "zh-CN")
    }

    @Test
    fun anotherLanguageFallsBackToTheApk() = assertServed("fr-FR", null, "de", "pt-BR")

    private fun assertServed(locale: String, expected: String?, vararg release: String) {
        installRelease(release.map { Bundle(it, listOf(text("lh_test_greeting", it))) })
        LingoHub.setLocale(Locale.forLanguageTag(locale))

        assertEquals(
            "$locale from a release with ${release.toList()}",
            expected ?: "Hello from the APK",
            application.getString(R.string.lh_test_greeting)
        )
    }
}
