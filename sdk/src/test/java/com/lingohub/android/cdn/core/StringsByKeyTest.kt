package com.lingohub.android.cdn.core

import com.lingohub.android.cdn.data.model.Bundle
import com.lingohub.android.cdn.data.model.Item
import com.lingohub.android.cdn.utils.configureLingoHub
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.whenever
import java.io.File
import java.util.Locale

/** Plurals need Android's ICU rules and are covered by the instrumented StringsByKeyTest. */
class StringsByKeyTest : BaseContextTest() {

    @TempDir
    lateinit var filesDir: File

    @BeforeEach
    override fun setup() {
        super.setup()
        whenever(baseContext.filesDir).thenReturn(filesDir)
        LingoHub.setLocale(Locale.ENGLISH)
    }

    @AfterEach
    override fun tearDown() {
        // The SDK is a singleton: leave no release behind for the next test class.
        bundleDir().deleteRecursively()
        configureLingoHub(baseContext)
        LingoHub.setLocale(Locale.ENGLISH)
        super.tearDown()
    }

    @Test
    fun `serves the release in the current language`() {
        install(
            Bundle("en", listOf(text("promo_42", "Spring sale"))),
            Bundle("de", listOf(text("promo_42", "Frühlingsangebot")))
        )

        assertEquals("Spring sale", LingoHub.getString("promo_42"))
        LingoHub.setLocale(Locale.GERMANY)
        assertEquals("Frühlingsangebot", LingoHub.getString("promo_42"))
    }

    @Test
    fun `returns null for whatever the release has no text for`() {
        install(Bundle("en", listOf(text("blank", ""), text("promo_42", "Spring sale"))))

        assertNull(LingoHub.getString("unknown"))
        assertNull(LingoHub.getString("unknown", "Alex"))
        assertNull(LingoHub.getString("blank"))
        assertNull(LingoHub.getStringArray("promo_42"))
        LingoHub.setLocale(Locale.FRENCH)
        assertNull(LingoHub.getString("promo_42"))
    }

    @Test
    fun `a region gets what it doesn't translate from the general language`() {
        install(
            Bundle("pt", listOf(text("promo_42", "Promoção"), text("only_pt", "Geral"))),
            Bundle("pt-BR", listOf(text("promo_42", "Oferta")))
        )
        LingoHub.setLocale(Locale.forLanguageTag("pt-BR"))

        assertEquals("Oferta", LingoHub.getString("promo_42"))
        assertEquals("Geral", LingoHub.getString("only_pt"))
    }

    @Test
    fun `returns null while no release is loaded`() {
        bundleDir().deleteRecursively()
        configureLingoHub(baseContext)

        assertNull(LingoHub.getString("promo_42"))
        assertNull(LingoHub.getString("promo_42", "Alex"))
        assertNull(LingoHub.getStringArray("promo_42"))
        assertNull(LingoHub.getQuantityString("promo_42", 3))
        assertNull(LingoHub.getQuantityString("promo_42", 3, 3))
    }

    @Test
    fun `fills in placeholders only when arguments are given`() {
        install(Bundle("en", listOf(text("discount", "%1\$s saves 20%%"))))

        assertEquals("%1\$s saves 20%%", LingoHub.getString("discount"))
        assertEquals("Alex saves 20%", LingoHub.getString("discount", "Alex"))
    }

    @Test
    fun `formats arguments for the current language`() {
        install(Bundle("de", listOf(text("price", "Preis: %,.2f €"))))
        LingoHub.setLocale(Locale.GERMANY)

        assertEquals("Preis: 1.234,50 €", LingoHub.getString("price", 1234.5))
    }

    @ParameterizedTest
    @ValueSource(strings = ["Hello %1\$d", "Hello %1\$s and %2\$s", "Hello %1\$s, 100%", "Hello %1\$y"])
    fun `a text that does not fit its arguments returns null instead of crashing the app`(broken: String) {
        install(Bundle("en", listOf(text("greeting", broken))))

        assertNull(LingoHub.getString("greeting", "Alex"))
    }

    @Test
    fun `an array handed out does not expose the release to changes`() {
        install(Bundle("en", listOf(Item("sizes", type = "ARRAY", valueArray = listOf("Small", "Large")))))

        LingoHub.getStringArray("sizes")!![0] = "changed by the app"

        assertArrayEquals(arrayOf("Small", "Large"), LingoHub.getStringArray("sizes"))
    }

    private fun text(key: String, value: String) = Item(key, type = "TEXT", value = value)

    private fun bundleDir() = File(filesDir, "lingohub")

    /** Stores a release where an earlier download left it, and starts the SDK. */
    private fun install(vararg bundles: Bundle) {
        bundleDir().mkdirs()
        File(bundleDir(), "strings.json").writeText(Json.encodeToString(bundles.toList()))
        configureLingoHub(baseContext)
    }
}
