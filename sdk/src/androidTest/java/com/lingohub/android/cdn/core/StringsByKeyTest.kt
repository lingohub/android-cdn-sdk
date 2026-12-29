package com.lingohub.android.cdn.core

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lingohub.android.cdn.data.model.Bundle
import com.lingohub.android.cdn.data.model.Item
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/** None of these keys has a resource in the test APK. */
@RunWith(AndroidJUnit4::class)
class StringsByKeyTest {

    @After
    fun resetLocale() = LingoHub.setLocale(Locale.ENGLISH)

    @Test
    fun aStoredTextIsServedFromConfigureOn() {
        val application = ApplicationProvider.getApplicationContext<TestApplication>()

        assertNull(application.textByKeyBeforeConfigure)
        assertEquals("Text by key from the release", application.textByKeyAfterConfigure)
    }

    @Test
    fun servesTextsAndArraysWithoutAResource() {
        LingoHub.setLocale(Locale.ENGLISH)
        installRelease(
            "en",
            text("promo_42", "Spring sale for %1\$s"),
            Item(key = "sizes_42", type = "ARRAY", valueArray = listOf("Small", "Large"))
        )

        assertEquals("Spring sale for %1\$s", LingoHub.getString("promo_42"))
        assertEquals("Spring sale for Alex", LingoHub.getString("promo_42", "Alex"))
        assertArrayEquals(arrayOf("Small", "Large"), LingoHub.getStringArray("sizes_42"))
    }

    @Test
    fun picksThePluralFormByTheRulesOfTheCurrentLanguage() {
        LingoHub.setLocale(Locale("ru"))
        installRelease(
            "ru",
            plural("apples_42", "one", "%d яблоко"),
            plural("apples_42", "few", "%d яблока"),
            plural("apples_42", "many", "%d яблок"),
            plural("apples_42", "other", "%d яблока (other)")
        )

        assertEquals("%d яблоко", LingoHub.getQuantityString("apples_42", 21))
        assertEquals("21 яблоко", LingoHub.getQuantityString("apples_42", 21, 21))
        assertEquals("3 яблока", LingoHub.getQuantityString("apples_42", 3, 3))
        assertEquals("5 яблок", LingoHub.getQuantityString("apples_42", 5, 5))
    }

    @Test
    fun aMissingPluralFormFallsBackToOther() {
        LingoHub.setLocale(Locale("ru"))
        installRelease("ru", plural("apples_42", "few", ""), plural("apples_42", "other", "%d яблока"))

        assertEquals("3 яблока", LingoHub.getQuantityString("apples_42", 3, 3))
        assertNull(LingoHub.getQuantityString("unknown_42", 3, 3))
    }

    /** The right form in the general language reads better than the wrong form in the regional one. */
    @Test
    fun aPluralFormTheRegionDoesNotHaveComesFromTheGeneralLanguage() {
        LingoHub.setLocale(Locale.UK)
        installRelease(
            listOf(
                Bundle("en", listOf(plural("trips_42", "one", "%d trip"), plural("trips_42", "other", "%d trips"))),
                Bundle("en-GB", listOf(plural("trips_42", "other", "%d journeys")))
            )
        )

        assertEquals("1 trip", LingoHub.getQuantityString("trips_42", 1, 1))
        assertEquals("3 journeys", LingoHub.getQuantityString("trips_42", 3, 3))
    }

    @Test
    fun aPluralThatDoesNotFitItsArgumentsReturnsNull() {
        LingoHub.setLocale(Locale.ENGLISH)
        installRelease("en", plural("apples_42", "other", "%1\$d apples for %2\$s"))

        assertNull(LingoHub.getQuantityString("apples_42", 3, 3))
        assertNull(LingoHub.getQuantityString("apples_42", 3, "three", "Alex"))
        assertEquals("3 apples for Alex", LingoHub.getQuantityString("apples_42", 3, 3, "Alex"))
    }
}
