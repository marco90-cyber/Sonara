package com.marco.mlplayer

import android.app.Activity
import android.app.Application
import android.net.ConnectivityManager
import android.os.Bundle
import com.marco.mlplayer.audio.AudioEngine
import com.marco.mlplayer.audio.TrackWaves
import com.marco.mlplayer.connect.Connect
import com.marco.mlplayer.data.Library
import com.marco.mlplayer.data.Region
import com.marco.mlplayer.data.Settings
import com.marco.mlplayer.feedback.Feedback
import com.marco.mlplayer.ui.AppEnv
import com.marco.mlplayer.util.AppLog
import com.marco.mlplayer.yt.AutoFix
import com.marco.mlplayer.yt.ImportRunner
import com.marco.mlplayer.yt.ImportScheduler
import com.marco.mlplayer.yt.Yt
import com.marco.mlplayer.yt.YtApi
import com.marco.mlplayer.yt.YtBackup
import com.marco.mlplayer.yt.YtDownloads
import com.marco.mlplayer.yt.YtImports
import com.marco.mlplayer.yt.YtOverrides
import com.marco.mlplayer.yt.YtStore
import com.marco.mlplayer.yt.potoken.BotGuardTokenGenerator
import com.marco.mlplayer.yt.potoken.SonaraPoTokenProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeStreamExtractor

class MLPlayerApp : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    lateinit var settings: Settings
        private set
    lateinit var library: Library
        private set
    lateinit var engine: AudioEngine
        private set
    /** Forme d'onda dei brani per la barra del lettore. */
    val waves by lazy { TrackWaves(this, settings, appScope) }
    lateinit var feedback: Feedback
        private set
    lateinit var ytStore: YtStore
        private set
    lateinit var ytImports: YtImports
        private set

    /** Applica il paese dei consigliati (scelto o rilevato da dove ci si trova) a YouTube Music e alle ricerche. */
    fun applyRegion() {
        val c = Region.effective(settings.region, this)
        YtApi.country = c
        Yt.setCountry(c)
        AppLog.i("Paese", "Consigliati per: $c")
    }

    /** Stato dell'interfaccia: sopravvive alla ricreazione dell'Activity. */
    val env: AppEnv by lazy { AppEnv(this) }

    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        settings = Settings(this)
        AppLog.verbose = settings.verboseLog
        library = Library(this)
        ytStore = YtStore(this)
        // token anti-bot di BotGuard (copiati da LastWave) per NewPipeExtractor
        BotGuardTokenGenerator.initialize(this)
        YoutubeStreamExtractor
            .setPoTokenProvider(SonaraPoTokenProvider())
        ytImports = YtImports(this)
        applyRegion()
        YtOverrides.init(this)
        AutoFix.enabled = { settings.autoFix }
        AutoFix.init(this)
        YtDownloads.init(this)
        YtBackup.init(this)
        val connectivity = getSystemService(ConnectivityManager::class.java)
        // con i dati mobili (o una rete a consumo) vale la qualità scelta per i dati, altrimenti quella del Wi-Fi
        Yt.qualityProvider = {
            if (runCatching { connectivity.isActiveNetworkMetered }.getOrDefault(false)) settings.qualityMobile else settings.qualityWifi
        }
        // l'app è visibile se almeno un'activity è avviata: a importazione finita in background si avvisa con una notifica
        registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityStarted(activity: Activity) { started++; ImportRunner.visible = true }
            override fun onActivityStopped(activity: Activity) { started--; ImportRunner.visible = started > 0 }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        ImportScheduler.apply(this)
        feedback = Feedback(this, settings)
        engine = AudioEngine(this, settings, library)
        engine.connectService()
        Connect.init(this)
    }
}
