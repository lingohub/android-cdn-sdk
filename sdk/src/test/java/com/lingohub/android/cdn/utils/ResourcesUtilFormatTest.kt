package com.lingohub.android.cdn.utils

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.IllegalFormatException
import java.util.Locale

/**
 * Regression tests for the double-format bug: OTA templates need exactly one
 * String.format pass, while the Resources.getString(id, *args) fallback is
 * already formatted and must be returned untouched. Formatting the fallback a
 * second time crashed on literal '%' characters (e.g. a resource using the
 * documented "%%" escape, or an argument value like "50% off").
 */
class ResourcesUtilFormatTest {

    @Test
    fun `OTA template is formatted exactly once`() {
        val result = formatTranslation(Locale.US, "key", "Loading: %1\$d%%", arrayOf(80)) {
            error("fallback must not be used when a translation exists")
        }
        assertEquals("Loading: 80%", result)
    }

    @Test
    fun `fallback with a literal percent from the double-escape is returned untouched`() {
        // What Resources.getString(id, 80) produces for the template "Loading: %1$d%%".
        // The old code re-formatted this and threw UnknownFormatConversionException.
        val result = formatTranslation(Locale.US, "key", null, arrayOf(80)) { "Loading: 80%" }
        assertEquals("Loading: 80%", result)
    }

    @Test
    fun `fallback with a percent-carrying argument is returned untouched`() {
        // The old code re-formatted this and threw IllegalFormatConversionException.
        val result = formatTranslation(Locale.US, "key", null, arrayOf("50% off")) { "Deal: 50% off" }
        assertEquals("Deal: 50% off", result)
    }

    @Test
    fun `OTA template is formatted with the given locale`() {
        val result = formatTranslation(Locale.GERMANY, "key", "Preis: %,.2f", arrayOf(1234.5)) {
            error("fallback must not be used when a translation exists")
        }
        assertEquals("Preis: 1.234,50", result)
    }

    @ParameterizedTest
    @ValueSource(strings = ["% 1\$d files", "%y files", "%d files, 100% done", "%2\$d files", "%s of %s", "%", "%-d files"])
    fun `a translation that does not fit its arguments is replaced by the fallback`(template: String) {
        val result = formatTranslation(Locale.US, "files", template, arrayOf(3)) { "3 packaged files" }

        assertEquals("3 packaged files", result)
    }

    @Test
    fun `a mistake in the packaged string throws as it does without the SDK`() {
        assertThrows(IllegalFormatException::class.java) {
            formatTranslation(Locale.US, "files", "%y files", arrayOf(3)) { String.format(Locale.US, "%d %d", 3) }
        }
    }
}
