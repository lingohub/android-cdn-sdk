package com.lingohub.android.cdn.core

import android.content.Context
import android.content.res.Resources
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lingohub.android.cdn.test.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.IllegalFormatException
import java.util.Locale

/** A mistake in a translation must not crash an app that is already installed (lingohub/organization#3254). */
@RunWith(AndroidJUnit4::class)
class BrokenPlaceholderTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val resources: Resources get() = context.applicationContext.resources

    @Before
    fun useEnglish() = LingoHub.setLocale(Locale.ENGLISH)

    @Test
    fun aBrokenTextShowsThePackagedOne() {
        for (broken in listOf("Welcome, %1\$ s", "Welcome, %y", "Welcome, %1\$d", "Welcome, %2\$s", "Welcome, %s 100%")) {
            installRelease("en", text("lh_test_welcome", broken))

            assertEquals(broken, "Welcome, Alex (APK)", resources.getString(R.string.lh_test_welcome, "Alex"))
        }
    }

    @Test
    fun aBrokenPluralFormShowsThePackagedOne() {
        installRelease(
            "en",
            plural("lh_test_messages", "one", "%d new message"),
            plural("lh_test_messages", "other", "%y new messages")
        )

        assertEquals("1 new message", resources.getQuantityString(R.plurals.lh_test_messages, 1, 1))
        assertEquals("3 messages (APK)", resources.getQuantityString(R.plurals.lh_test_messages, 3, 3))
    }

    /** The resources of an Application that returns translated ones, and is then wrapped: a copy of a copy. */
    @Test
    fun aBrokenTextShowsThePackagedOneAlsoInAWrappedApplication() {
        val wrapped = LingoHub.wrap(context.applicationContext).resources
        installRelease("en", text("lh_test_welcome", "Welcome, %y"), plural("lh_test_messages", "other", "%y new messages"))

        assertEquals("Welcome, Alex (APK)", wrapped.getString(R.string.lh_test_welcome, "Alex"))
        assertEquals("3 messages (APK)", wrapped.getQuantityString(R.plurals.lh_test_messages, 3, 3))
        assertThrows(IllegalFormatException::class.java) { wrapped.getQuantityString(R.plurals.lh_test_messages, 3, "three") }
    }

    @Test
    fun wrongArgumentsThrowAsWithoutTheSdk() {
        installRelease("en", text("lh_test_welcome", "Welcome back, %1\$s"), plural("lh_test_messages", "other", "%d new messages"))

        assertThrows(IllegalFormatException::class.java) { resources.getString(R.string.lh_test_welcome, *emptyArray()) }
        assertThrows(IllegalFormatException::class.java) { resources.getQuantityString(R.plurals.lh_test_messages, 3, "three") }
    }

    @Test
    fun aTextReadWithoutArgumentsStaysAsItIs() {
        installRelease("en", text("lh_test_welcome", "Welcome, %y"))

        assertEquals("Welcome, %y", resources.getString(R.string.lh_test_welcome))
    }
}
