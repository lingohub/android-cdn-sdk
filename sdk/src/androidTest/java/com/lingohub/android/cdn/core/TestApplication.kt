package com.lingohub.android.cdn.core

import android.app.Application
import android.content.res.Resources
import com.lingohub.android.cdn.data.model.Bundle
import com.lingohub.android.cdn.data.model.Environment
import com.lingohub.android.cdn.data.model.Item
import com.lingohub.android.cdn.test.R
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

class TestApplication : Application() {
    private val lingoHubContext by lazy { LingoHub.wrap(baseContext) }

    /** What getString() returned before LingoHub.configure() ran. */
    lateinit var greetingBeforeConfigure: String
        private set

    /** What LingoHub.getString(key) returned before LingoHub.configure() ran. */
    var textByKeyBeforeConfigure: String? = "not looked up yet"
        private set

    /** What the first lookup returned, on the main thread and right after LingoHub.configure(). */
    lateinit var firstLookupAfterConfigure: String
        private set

    /** What LingoHub.getString(key) returned right after LingoHub.configure(). */
    var textByKeyAfterConfigure: String? = null
        private set

    override fun getResources(): Resources = lingoHubContext.resources

    override fun onCreate() {
        super.onCreate()
        storeReleaseOfAnEarlierStart()
        greetingBeforeConfigure = getString(R.string.lh_test_greeting)
        textByKeyBeforeConfigure = LingoHub.getString("promo_42")
        LingoHub.configure(this, apiKey = "lh-cdn_instrumented-test", environment = Environment.TEST)
        textByKeyAfterConfigure = LingoHub.getString("lh_test_first_lookup")
        firstLookupAfterConfigure = getString(R.string.lh_test_first_lookup)
    }

    /** Where the SDK keeps an installed release, so that this process starts like the ones after an update. */
    private fun storeReleaseOfAnEarlierStart() {
        val release = File(filesDir, "lingohub").apply { deleteRecursively(); mkdirs() }
        val item = Item(key = "lh_test_first_lookup", type = "TEXT", value = "First lookup from the release")
        File(release, "strings.json")
            .writeText(Json.encodeToString(listOf(Bundle(Locale.getDefault().toLanguageTag(), listOf(item)))))
    }
}
