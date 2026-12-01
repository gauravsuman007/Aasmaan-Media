package dev.mux.shell

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.provider.Settings
import dev.mux.shell.direct.ScraperRuntime
import dev.mux.shell.download.DownloadStore
import dev.mux.shell.net.MuxHttp
import dev.mux.shell.lock.AppLocks
import dev.mux.shell.shell.MuxApps
import dev.mux.shell.offline.ManifestStore
import dev.mux.shell.player.ProgressStore
import java.util.UUID

class App : Application() {
    lateinit var prefs: Prefs; private set
    lateinit var http: MuxHttp; private set
    lateinit var downloads: DownloadStore; private set
    lateinit var manifests: ManifestStore; private set
    lateinit var progress: ProgressStore; private set
    val apps: MuxApps by lazy { MuxApps(this) }
    val locks: AppLocks by lazy { AppLocks(this) }
    /** Resolves web links on this phone; builds nothing until first asked. */
    val scrapers: ScraperRuntime by lazy { ScraperRuntime(this) }

    /** Stable for this install; sent as X-Mux-Client so the multiplexer can tell the shell apart. */
    val installId: String by lazy {
        prefs.getBlob("installId") ?: UUID.randomUUID().toString().also { prefs.putBlob("installId", it) }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        hideFromRecents()
        prefs = Prefs(this)
        http = MuxHttp(this)
        manifests = ManifestStore(prefs)
        progress = ProgressStore(this)
        downloads = DownloadStore(this)

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_DOWNLOADS, "Downloads", NotificationManager.IMPORTANCE_LOW),
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_ALERTS, "Download problems", NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    /**
     * Recent apps shows no picture of what was last on screen. Android 13+ has
     * a switch for exactly that, which leaves screenshots working; older
     * versions only have FLAG_SECURE, which blocks screenshots too.
     */
    private fun hideFromRecents() {
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (Build.VERSION.SDK_INT >= 33) activity.setRecentsScreenshotEnabled(false)
                else activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }

            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    val deviceName: String
        get() = Settings.Global.getString(contentResolver, "device_name") ?: android.os.Build.MODEL

    companion object {
        const val CH_DOWNLOADS = "downloads"
        const val CH_ALERTS = "alerts"
        lateinit var instance: App; private set
    }
}

val Context.app: App get() = applicationContext as App
