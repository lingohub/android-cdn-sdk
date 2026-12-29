package com.lingohub.android.cdn.core

import android.app.Application
import android.content.res.Resources
import com.lingohub.android.cdn.data.model.Environment
import com.lingohub.android.cdn.test.R

class TestApplication : Application() {
    private val lingoHubContext by lazy { LingoHub.wrap(baseContext) }

    /** What getString() returned before LingoHub.configure() ran. */
    lateinit var greetingBeforeConfigure: String
        private set

    /** What LingoHub.getString(key) returned before LingoHub.configure() ran. */
    var textByKeyBeforeConfigure: String? = "not looked up yet"
        private set

    override fun getResources(): Resources = lingoHubContext.resources

    override fun onCreate() {
        super.onCreate()
        greetingBeforeConfigure = getString(R.string.lh_test_greeting)
        textByKeyBeforeConfigure = LingoHub.getString("promo_42")
        LingoHub.configure(this, apiKey = "lh-cdn_instrumented-test", environment = Environment.TEST)
    }
}
