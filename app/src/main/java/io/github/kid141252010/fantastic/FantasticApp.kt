package io.github.kid141252010.fantastic

import android.os.Build
import android.os.Process
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeClient
import io.github.kid141252010.fantastic.apple.runtime.AppleLoginState
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeAvailability
import android.app.Application
import android.app.Activity
import android.os.Bundle
import android.content.res.Configuration
import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.localization.AppLanguages
import io.github.kid141252010.fantastic.data.AppleCatalogApi
import io.github.kid141252010.fantastic.data.AppleDeviceHttp
import io.github.kid141252010.fantastic.data.ServerRegions
import io.github.kid141252010.fantastic.data.FantasticApi
import io.github.kid141252010.fantastic.data.LibraryDatabase
import io.github.kid141252010.fantastic.data.MusicLibrary
import io.github.kid141252010.fantastic.data.MusicProvider
import io.github.kid141252010.fantastic.data.ProviderAccountClient
import io.github.kid141252010.fantastic.data.ProviderAccountStore
import io.github.kid141252010.fantastic.data.QqAccountClient
import io.github.kid141252010.fantastic.data.NeteaseAccountClient
import io.github.kid141252010.fantastic.data.NeteaseApi
import io.github.kid141252010.fantastic.data.Prefs
import io.github.kid141252010.fantastic.data.QqApi
import io.github.kid141252010.fantastic.data.LyricPhraseDictionary
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.ProviderOnlineLibraryAdapter
import io.github.kid141252010.fantastic.data.AppleOnlineLibraryAdapter
import io.github.kid141252010.fantastic.data.OnlineLibraryStore
import io.github.kid141252010.fantastic.data.LibrarySyncCoordinator
import io.github.kid141252010.fantastic.data.LibraryMigrationCoordinator
import io.github.kid141252010.fantastic.data.OnlineLibrarySync
import io.github.kid141252010.fantastic.data.LibraryDisplay
import io.github.kid141252010.fantastic.data.writeBlocks
import io.github.kid141252010.fantastic.lyrics.LyricsController
import io.github.kid141252010.fantastic.lyrics.LyricsRepository
import io.github.kid141252010.fantastic.fonts.FontRepository
import io.github.kid141252010.fantastic.fonts.FontState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import io.github.kid141252010.fantastic.playback.AudioFileTransfer
import io.github.kid141252010.fantastic.playback.NativeAudioHttp
import io.github.kid141252010.fantastic.playback.OfflineDownloads
import io.github.kid141252010.fantastic.playback.PlaybackCache
import io.github.kid141252010.fantastic.playback.PlayerConnection
import io.github.kid141252010.fantastic.playback.createMotionArtworkDataSource
import io.github.kid141252010.fantastic.playback.AppleReplayCache
import io.github.kid141252010.fantastic.playback.AppleResolvedTrack
import io.github.kid141252010.fantastic.playback.AppleBufferPolicy
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.network.NetworkFetcher
import io.github.kid141252010.fantastic.playback.AppleServerPlayback
import android.util.Log
import okhttp3.Dispatcher
import java.io.File

/** 手动依赖注入：整个进程共用一份设置、API 客户端和播放器连接。 */
class FantasticApp : Application(), SingletonImageLoader.Factory {
    override fun newImageLoader(context: PlatformContext): ImageLoader = ImageLoader.Builder(context)
        .components { add(NetworkFetcher.Factory(networkClient = NetworkCoordinator::artworkClient)) }
        .build()

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        AppleBufferPolicy.trimMemory(level)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onLowMemory() {
        super.onLowMemory()
        AppleBufferPolicy.trimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
    }

    lateinit var prefs: Prefs
        private set
    lateinit var api: FantasticApi
        private set
    internal lateinit var fonts: FontRepository
        private set
    val player: PlayerConnection by lazy { PlayerConnection(this) }
    internal val appleRuntime by lazy { AppleRuntimeClient(this) }
    internal val appleMediaClient by lazy {
        api.client.newBuilder().dispatcher(Dispatcher().apply {
            maxRequests = 16
            maxRequestsPerHost = 16
        }).build()
    }
    internal val audioHttp by lazy { NativeAudioHttp(api.client) }
    private val audioTransfer by lazy { AudioFileTransfer(this, prefs, appleMediaClient, audioHttp, netease) }
    internal val downloads by lazy { OfflineDownloads(this, prefs, audioTransfer) }
    internal val playbackCache by lazy { PlaybackCache(this, prefs, audioTransfer) }
    internal val appleReplayCache by lazy {
        AppleReplayCache<AppleResolvedTrack> { event, values ->
            if (BuildConfig.DEBUG) Log.d("FantasticPlayback", "apple-replay event=$event hits=${values.hits} " +
                "misses=${values.misses} cachedBytes=${values.cachedBytes} evictions=${values.evictions} intervals=${values.intervals}")
        }
    }
    internal val appleServerPlayback by lazy { AppleServerPlayback(this) }
    val apple by lazy {
        AppleCatalogApi(api, prefs, File(cacheDir, "apple-motion-artwork.json"), appleRuntime).apply {
            deviceAccountKey = { appleRuntime.state.value.accountKey }
            deviceHttp = AppleDeviceHttp(appleRuntime)
        }
    }
    internal val serverRegions by lazy { ServerRegions(this, api.client) }
    internal val motionArtworkDataSource by lazy { createMotionArtworkDataSource(this) }
    val netease by lazy { NeteaseApi(api, prefs, neteaseAccount) }
    internal val providerAccounts by lazy { ProviderAccountStore(this) }
    internal val qqAccount by lazy { QqAccountClient(providerAccounts) }
    internal val neteaseAccount by lazy { NeteaseAccountClient(providerAccounts) }
    val qq by lazy { QqApi(api, prefs, qqAccount) }
    internal val libraryDatabase by lazy { LibraryDatabase.get(this) }
    val library by lazy { MusicLibrary(this, libraryDatabase, ::canSaveLocally) }
    internal val onlineAppleLibrary by lazy { AppleOnlineLibraryAdapter(apple, appleRuntime) }
    internal val librarySyncCoordinator by lazy { LibrarySyncCoordinator(onlineLibraryStore) }
    internal val onlineQqLibrary get() = qqAccount
    internal val onlineNeteaseLibrary get() = neteaseAccount
    internal val onlineLibraryStore by lazy { OnlineLibraryStore(this, libraryDatabase) }
    internal val libraryDisplay by lazy { LibraryDisplay(this) }
    internal val onlineLibrarySync by lazy { OnlineLibrarySync(this) }
    internal val libraryMigration by lazy {
        LibraryMigrationCoordinator(
            context = this,
            library = library,
            onlineLibraryStore = onlineLibraryStore,
            syncCoordinator = librarySyncCoordinator,
            isCurrentAccount = { expected -> onlineLibraryAdapter(expected.source).currentAccount() == expected },
            currentBlocks = { onlineLibraryStore.account(it)?.writeBlocks().orEmpty() },
        )
    }

    internal fun onlineLibraryAdapter(source: Source): ProviderOnlineLibraryAdapter = when (source) {
        Source.Apple -> onlineAppleLibrary
        Source.QQ -> onlineQqLibrary
        Source.Netease -> onlineNeteaseLibrary
    }

    internal fun canSaveLocally(source: Source): Boolean = when (source) {
        Source.Apple -> appleRuntime.state.value.let { state ->
            state.availability == AppleRuntimeAvailability.Unsupported ||
                state.availability == AppleRuntimeAvailability.Ready && state.accountKey == null &&
                (state.login == AppleLoginState.SignedOut || state.login == AppleLoginState.Failed)
        }
        Source.QQ -> MusicProvider.QQ !in providerAccounts.summaries.value
        Source.Netease -> MusicProvider.Netease !in providerAccounts.summaries.value
    }
    internal val lyricPhraseDictionary by lazy { LyricPhraseDictionary(this, prefs) }
    private val lyricRepository = lazy { LyricsRepository(this) }
    private val lyricsDelegate = lazy { LyricsController(this, lyricRepository.value, player, prefs) }
    val lyrics by lyricsDelegate

    internal fun onAppLanguageChanged() {
        if (lyricsDelegate.isInitialized()) lyrics.onAppleOptionsChanged()
        else if (lyricRepository.isInitialized()) lyricRepository.value.refreshOptions()
    }

    internal fun providerClient(provider: MusicProvider): ProviderAccountClient = when (provider) {
        MusicProvider.QQ -> qqAccount
        MusicProvider.Netease -> neteaseAccount
    }

    override fun onCreate() {
        super.onCreate()
        if (isAppleRuntimeProcess()) return
        NetworkCoordinator.start(this)
        AppLanguages.initialize(this)
        AppText.refresh(this)
        prefs = Prefs(this)
        api = FantasticApi(prefs)
        fonts = FontRepository(this)
        var started = 0
        var ready = false
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                if (++started == 1 && ready) onlineLibrarySync.foregroundChanged(true)
            }
            override fun onActivityStopped(activity: Activity) {
                if (--started == 0 && ready && !activity.isChangingConfigurations) {
                    onlineLibrarySync.foregroundChanged(false)
                }
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        // Do not create account or library data while Lite is deciding whether this is a fresh install.
        CoroutineScope(Dispatchers.Main.immediate).launch {
            fonts.state.first { it is FontState.Ready }
            ready = true
            apple.startAccountRegionUpdates()
            serverRegions.start(prefs.baseUrl)
            lyricRepository.value.start()
            if (started > 0) onlineLibrarySync.foregroundChanged(true)
        }
    }

    private fun isAppleRuntimeProcess(): Boolean {
        val processName = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName()
        else runCatching { File("/proc/${Process.myPid()}/cmdline").readText().trim('\u0000') }.getOrNull()
        return processName == "$packageName:apple_runtime"
    }
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isAppleRuntimeProcess()) return
        AppText.refresh(this)
        onAppLanguageChanged()
    }
}
