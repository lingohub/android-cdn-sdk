package com.lingohub.android.cdn.core

import android.content.Context
import android.content.pm.ApplicationInfo
import android.icu.text.PluralRules
import androidx.activity.ComponentActivity
import androidx.annotation.Keep
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.app.ViewPumpAppCompatDelegate
import com.lingohub.android.cdn.data.model.BundleInfo
import com.lingohub.android.cdn.data.model.Environment
import com.lingohub.android.cdn.ui.InflationInterceptor
import com.lingohub.android.cdn.utils.BundleHelper
import com.lingohub.android.cdn.utils.LingoHubLogLevel
import com.lingohub.android.cdn.utils.LingoHubLogger
import com.lingohub.android.cdn.utils.SnapKitHelper
import com.lingohub.android.cdn.utils.pluralKeyword
import com.lingohub.android.cdn.data.Api
import com.lingohub.android.cdn.data.FileHelper
import com.lingohub.android.cdn.data.IFileHelper
import com.lingohub.android.cdn.data.IPreferences
import com.lingohub.android.cdn.data.IRepository
import com.lingohub.android.cdn.data.LingoHubScope
import com.lingohub.android.cdn.data.Preferences
import com.lingohub.android.cdn.data.StoredReleaseGate
import com.lingohub.android.cdn.data.UpdatePolicy
import com.lingohub.android.cdn.data.Updater
import com.lingohub.android.cdn.data.diskDispatcher
import dev.b3nedikt.viewpump.ViewPump
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.*
import java.util.concurrent.TimeUnit

@Keep
object LingoHub {

    internal var apiKey: String? = null
    internal lateinit var appVersionName: String
    internal lateinit var packageName: String
    internal lateinit var api: Api

    // Set last by configure(), which can run while another thread calls update()
    @Volatile
    internal lateinit var updater: Updater
    internal lateinit var preferences: IPreferences

    // Random per-install identifier sent as clientUser for usage metering.
    // Deliberately not a hardware identifier: it is app-scoped, cannot be
    // correlated across apps, and resets on uninstall/clear-data.
    internal lateinit var clientId: String
    internal lateinit var fileHelper: IFileHelper
    internal lateinit var environment: Environment

    // Created up front: wrapped contexts look up strings before configure()
    // runs and then simply see no release until the first refresh.
    private val bundleHelper = BundleHelper()

    // Lookups after the first configure() of the process wait here until the stored release is read.
    // A later configure() doesn't hold them back: they keep getting the release that is loaded.
    private val storedReleaseGate = StoredReleaseGate()

    /** Reads the stored release after configure(). Update cycles start when it is done, see [Updater]. */
    @Volatile
    internal var storedReleaseRead: Job = Job().apply { complete() }
        private set
    private val emptyRepository: IRepository = object : IRepository {}

    // Serializes every bundle state transition (app-version purge, initial
    // refresh, install + refresh after an update) so their disk operations
    // cannot interleave and an older snapshot can never be published last.
    internal val bundleTransitionLock = Mutex()

    // One configure() call at a time: an updater must never get a part of its configuration from another call.
    private val configurationLock = Any()

    // Guards configurationGeneration. Only held for a moment: update cycles take it on the main thread, which
    // must not wait for a configure() call on another thread.
    private val generationLock = Any()

    // Counts configure() calls. An update cycle belongs to the configuration it started with: once the
    // app configures the SDK again, the cycle stops without changes (see Updater and runIfConfigured).
    @Volatile
    internal var configurationGeneration = 0L
        private set

    private var storedReleaseRequested = false

    // Add UpdateManager instance
    private val updateManager by lazy { UpdateManager.getInstance() }

    // The minimum time between update checks: the app's choice (setMinimumCheckInterval), otherwise
    // 15 minutes, and none in debuggable builds so that every update() call checks during development.
    @Volatile
    internal var minimumCheckIntervalOverrideMs: Long? = null

    @Volatile
    private var debuggable = false

    internal val minimumCheckIntervalMs: Long
        get() = minimumCheckIntervalOverrideMs
            ?: if (debuggable) 0 else UpdatePolicy.RELEASE_MINIMUM_CHECK_INTERVAL_MS

    @Keep
    @JvmStatic
    fun configure(
        context: Context,
        apiKey: String,
        environment: Environment? = Environment.PRODUCTION,
        logLevel: LingoHubLogLevel = LingoHubLogLevel.NONE
    ) = synchronized(configurationLock) {
        // Supersedes running update cycles before anything changes; one that is activating its
        // release right now finishes that first (see runIfConfigured)
        synchronized(generationLock) { configurationGeneration++ }
        LingoHubLogger.init(logLevel)
        SnapKitHelper.enableIfTest()
        this.environment = environment ?: Environment.PRODUCTION
        this.apiKey = apiKey
        this.preferences = Preferences(context)
        this.clientId = preferences.getClientId()
            ?: UUID.randomUUID().toString().also { preferences.saveClientId(it) }
        packageName = context.packageName
        val packageInfo = context.packageManager.getPackageInfo(packageName, 0)
        appVersionName = packageInfo.versionName.toString()
        debuggable = ((context.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_DEBUGGABLE) != 0

        fileHelper = FileHelper(context.filesDir)

        this.api = Api.Companion.build()

        ViewPump.init(InflationInterceptor)

        readStoredRelease()

        // Last, and with the whole configuration: until then, update() on another thread gets the updater of the
        // configuration before, whose cycles stop
        this.updater = Updater(LingoHubScope())
    }

    /**
     * Reads the release stored on the device, away from the main thread: that one is busy until the first
     * screen is up, and waits in its first lookup for the release to be read.
     */
    private fun readStoredRelease() {
        val firstRead = !storedReleaseRequested
        storedReleaseRequested = true
        if (firstRead) storedReleaseGate.close()
        // The next configure() can replace them, with those of another storage, before this is done
        val preferences = preferences
        val fileHelper = fileHelper
        val appVersion = appVersionName
        storedReleaseRead = CoroutineScope(diskDispatcher).launch {
            bundleTransitionLock.withLock {
                try {
                    purgeBundleOnAppUpdate(preferences, fileHelper, appVersion)
                    bundleHelper.refresh(fileHelper)
                } finally {
                    if (firstRead) storedReleaseGate.open()
                }
                // Lookups don't wait for this, but the update cycles of this configuration do
                fileHelper.removeUnfinishedInstall()
            }
        }
    }

    @Keep
    @JvmStatic
    fun getAppCompatDelegate(
        activity: ComponentActivity,
        baseDelegate: AppCompatDelegate
    ): AppCompatDelegate {
        return ViewPumpAppCompatDelegate(
            baseDelegate = baseDelegate,
            baseContext = activity,
            wrapContext = { baseContext -> LingoHubContextWrapper(baseContext) }
        )
    }

    /**
     * Returns a context whose string lookups (`getString`, `getText`,
     * `getQuantityString`, `getStringArray`) serve the downloaded translations
     * and fall back to the strings packaged in the app. Use it where the
     * Activity delegate does not reach: the `Application`, `Service`s and
     * `BroadcastReceiver`s.
     *
     * In an `Application` or `Service`, create it once and return its
     * resources from `getResources()`. Do not pass it to
     * `Application.attachBaseContext()`: the app then crashes when Android
     * delivers a broadcast to a receiver declared in the manifest. In a
     * `BroadcastReceiver`, wrap the context `onReceive()` gets. See the README
     * for the full pattern.
     *
     * Safe to call before [configure] (lookups return the packaged strings
     * until then) and from any thread. Wrapping a wrapped context returns it
     * unchanged.
     */
    @Keep
    @JvmStatic
    fun wrap(base: Context): Context =
        base as? LingoHubContextWrapper ?: LingoHubContextWrapper(base)

    /**
     * Checks the CDN for a newer release and installs it; [LingoHubUpdateListener]s hear about the
     * outcome. Call it whenever your app starts or comes to the foreground: within the minimum interval
     * after the last successful update (see [setMinimumCheckInterval]) it returns without contacting the
     * CDN, and while a failure has paused update checks, it reports that failure to
     * [LingoHubUpdateListener.onFailure] the same way (see "Failures and retries" in the README).
     */
    @Keep
    @JvmStatic
    fun update() {
        ensureInit()
        LingoHubLogger.logger.onInfo("checking for bundle update (${environment.name})")
        updater.update()
    }

    /**
     * Sets the minimum time between update checks. For this long after the last successful update,
     * [update] returns without contacting the CDN. Defaults to 15 minutes, and to 0 in debuggable
     * builds so that every call checks while you develop. Pauses after failed checks apply regardless
     * of it. Negative values count as 0.
     */
    @Keep
    @JvmStatic
    fun setMinimumCheckInterval(interval: Long, unit: TimeUnit) {
        minimumCheckIntervalOverrideMs = unit.toMillis(interval.coerceAtLeast(0))
    }

    @Keep
    @JvmStatic
    fun setLocale(locale: Locale) {
        LocaleProvider.currentLocale = locale
    }

    /**
     * The locale currently used to resolve translations. Falls back to the
     * device locale until [setLocale] is called. Use it to restore UI state
     * after an Activity recreation.
     */
    @Keep
    @JvmStatic
    fun getCurrentLocale(): Locale {
        return LocaleProvider.currentLocale
    }

    internal fun stringRequested(key: String, string: String) {
        SnapKitHelper.addString(key, string)
    }

    private fun ensureInit() {
        // Set last by configure(): on another thread, update() can also come while the first configure() is running
        if (!::updater.isInitialized) {
            throw LingoHubSDKError("The apiKey is missing.")
        }
    }

    /**
     * Runs [block] if the SDK is still configured as in [generation] and returns whether it did. configure()
     * waits for [block] meanwhile, so what [block] changes, such as the live bundle, changes entirely before
     * the app configures the SDK again, or not at all. Keep [block] brief: configure() usually runs on the main thread.
     */
    internal fun runIfConfigured(generation: Long, block: () -> Unit): Boolean = synchronized(generationLock) {
        if (generation != configurationGeneration) return false
        block()
        true
    }

    /**
     * Serves a release an update cycle just activated in [files] (see Updater) and tells the listeners. What its
     * lookups need is built on [dispatcher]: that takes too long for the main thread.
     */
    internal suspend fun onBundleUpdated(
        bundleInfo: BundleInfo,
        dispatcher: CoroutineDispatcher,
        files: IFileHelper = fileHelper
    ) {
        // Await the disk read before notifying listeners, so lookups they
        // trigger already resolve against the new release.
        if (!withContext(dispatcher) { bundleHelper.refresh(files) }) {
            throw LingoHubSDKError("The new LingoHub bundle can't be read, the app keeps the previous one.")
        }
        LingoHubLogger.logger.onInfo("downloaded new bundle with id: ${bundleInfo.id}")

        updateManager.notifyDataChanged()
    }

    internal suspend fun purgeBundleOnAppUpdate(
        preferences: IPreferences = this.preferences,
        fileHelper: IFileHelper = this.fileHelper,
        currentAppVersion: String = appVersionName
    ) {
        val savedMetadata = preferences.getBundleMetadata()
        val bundleAppVersion = savedMetadata?.appVersion

        LingoHubLogger
            .logger.onInfo("checking metadata $savedMetadata")
        if (bundleAppVersion != null && bundleAppVersion != currentAppVersion) {
            LingoHubLogger.logger.onInfo("bundle update required due to app version change $bundleAppVersion to $currentAppVersion")
            LingoHubLogger.logger.onInfo("app has been updated to $currentAppVersion, clearing local bundle (for app version $bundleAppVersion)")
            // An update started right after configure() waits for this, so it
            // reports no stale clientRelease to the server.
            preferences.clearBundleMetadata()
            fileHelper.deleteBundle()
        }
    }

    internal fun getRepository(locale: Locale): IRepository {
        storedReleaseGate.await()
        return bundleHelper.repositoryForLocale(locale) ?: emptyRepository
    }

    @Keep
    @JvmStatic
    fun addUpdateListener(listener: LingoHubUpdateListener) {
        updateManager.addLoadingStateListener(listener)
    }

    @Keep
    @JvmStatic
    fun removeUpdateListener(listener: LingoHubUpdateListener) {
        updateManager.removeLoadingStateListener(listener)
    }

    /**
     * Returns the text the downloaded release has for [key], in the current language (see [setLocale]).
     * Use it for keys your app only knows at runtime, or that were added in LingoHub after the app was
     * built: these have no `R.string` id. For all other strings keep using `getString(R.string...)`, which
     * falls back to the strings packaged in the app.
     *
     * Returns null, never a packaged string, when the release has no text for the key in this language,
     * and while no release is loaded: before [configure], until the first download, and after an app
     * update until the next download. Always provide a fallback.
     *
     * The text is returned as it is in LingoHub: placeholders are not filled in, and `%%` stays `%%`.
     *
     * Safe to call from any thread, and before [configure].
     */
    @Keep
    @JvmStatic
    fun getString(key: String): String? =
        getRepository(getCurrentLocale()).getText(key)?.toString()
            ?.also { stringRequested(key, it) }

    /**
     * Like [getString] without arguments, with the placeholders filled in as `String.format` does it for
     * the current language.
     *
     * Also returns null when the text does not fit [formatArgs], for example a `%d` for an argument that
     * is not a number: a mistake in a published translation must not crash the app. The SDK logs it.
     */
    @Keep
    @JvmStatic
    fun getString(key: String, vararg formatArgs: Any?): String? {
        val locale = getCurrentLocale()
        return getRepository(locale).getText(key)?.toString()
            ?.let { formatOrNull(key, it, locale, formatArgs) }
            ?.also { stringRequested(key, it) }
    }

    /**
     * Returns the plural form the downloaded release has for [key] and [quantity], in the current language.
     * The language's plural rules pick the form, as in Android's `getQuantityString`; when the release does
     * not have that form, the `other` form is returned.
     *
     * Returns null in the same cases as [getString], and like there, placeholders are not filled in.
     */
    @Keep
    @JvmStatic
    fun getQuantityString(key: String, quantity: Int): String? =
        quantityText(key, quantity, getCurrentLocale())
            ?.also { stringRequested(key, it) }

    /**
     * Like [getQuantityString] without arguments, with the placeholders filled in. As in Android, [quantity]
     * only picks the plural form: pass it again in [formatArgs] to show the number.
     *
     * Also returns null when the text does not fit [formatArgs], see [getString].
     */
    @Keep
    @JvmStatic
    fun getQuantityString(key: String, quantity: Int, vararg formatArgs: Any?): String? {
        val locale = getCurrentLocale()
        return quantityText(key, quantity, locale)
            ?.let { formatOrNull(key, it, locale, formatArgs) }
            ?.also { stringRequested(key, it) }
    }

    /**
     * Returns the string array the downloaded release has for [key], in the current language, or null in the
     * same cases as [getString]. An array that isn't fully translated is not part of a release.
     */
    @Keep
    @JvmStatic
    fun getStringArray(key: String): Array<String>? =
        getRepository(getCurrentLocale()).getTextArray(key)
            ?.map { it.toString() }?.toTypedArray()

    private fun quantityText(key: String, quantity: Int, locale: Locale): String? {
        // One repository for both lookups: a release installed in between must not mix with this one.
        val repository = getRepository(locale)
        // Also keeps Android's plural rules, which unit tests of an app don't have, out of the way
        if (repository === emptyRepository) return null
        val text = repository.getPlural(key, pluralKeyword(quantity, locale))
            ?: repository.getPlural(key, PluralRules.KEYWORD_OTHER)
        return text?.toString()
    }

    private fun formatOrNull(key: String, template: String, locale: Locale, args: Array<out Any?>): String? =
        try {
            String.format(locale, template, *args)
        } catch (e: IllegalFormatException) {
            LingoHubLogger.warn(e) { "the text for key '$key' does not fit its format arguments: $e" }
            null
        }

}
