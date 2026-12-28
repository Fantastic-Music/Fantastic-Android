package io.github.kid141252010.fantastic.playback
import io.github.kid141252010.fantastic.data.BackendText

import android.content.Context
import io.github.kid141252010.fantastic.localization.AppLanguages
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import io.github.kid141252010.fantastic.MainActivity
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.data.NeteaseAudio
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import io.github.kid141252010.fantastic.data.MembershipState
import io.github.kid141252010.fantastic.data.PlaybackDebugDiagnostics
import io.github.kid141252010.fantastic.data.ProviderAudioAddress
import io.github.kid141252010.fantastic.data.ProviderAudioException
import io.github.kid141252010.fantastic.data.ProviderAudioFailure
import io.github.kid141252010.fantastic.data.ProviderAudioStage
import io.github.kid141252010.fantastic.data.ProviderLoginException
import io.github.kid141252010.fantastic.data.asAudioFailure
import kotlinx.coroutines.CancellationException
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.musicProvider
import java.io.IOException

/** 后台播放服务：持有 ExoPlayer 和 MediaSession，通知栏、耳机按键、蓝牙控制都走这里。 */
class PlaybackService : MediaSessionService() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguages.wrap(newBase))
    }

    private var session: MediaSession? = null

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        val app = application as FantasticApp
        val cache = app.playbackCache
        val requests = NativeAudioRequests()
        val providerSessionCurrent: (NativeSong) -> Boolean = { song ->
            val account = song.source.musicProvider?.let(app.providerAccounts::session)
            account?.accountId == song.providerAccountId && account?.sessionId == song.providerSessionId
        }
        val providerAudioResolver: suspend (NativeAudioRequests.Request) -> ProviderAudioAddress? = resolver@ { request ->
            val song = request.song
            val provider = song.source.musicProvider ?: return@resolver null
            val generation = app.providerAccounts.generation(provider)
            val isCurrent = {
                providerSessionCurrent(song) && app.providerAccounts.generation(provider) == generation
            }
            if (!isCurrent()) {
                request.grant.invalidate()
                throw ProviderAudioException(provider, ProviderAudioStage.Account, ProviderAudioFailure.AccountChanged)
            }
            val account = app.providerAccounts.session(provider)
            var grantedMembership = account?.membership
            fun rememberMembership(expected: MembershipState) {
                if (!isCurrent()) {
                    throw ProviderAudioException(provider, ProviderAudioStage.Account, ProviderAudioFailure.AccountChanged)
                }
                val current = app.providerAccounts.session(provider)
                if (current == null || current.membership != expected || current.membershipCheckedAtMs <= 0) {
                    throw ProviderAudioException(provider, ProviderAudioStage.Membership, ProviderAudioFailure.Membership)
                }
                grantedMembership = current.membership
            }
            val force = synchronized(request) {
                request.forceResolve.also { request.forceResolve = false }
            }
            request.grant.resolve(
                force = force,
                isCurrent = isCurrent,
                reusable = {
                    val current = app.providerAccounts.session(provider)
                    if (song.providerAccountId == null) current == null else {
                        current != null && current.membership == grantedMembership &&
                            current.membershipCheckedAtMs > 0 && when (current.membership) {
                                MembershipState.Active -> current.membershipExpiresAtMs?.let { it > System.currentTimeMillis() } != false
                                MembershipState.Inactive -> true
                                MembershipState.Unknown -> false
                            }
                    }
                },
                loader = loader@ {
                    if (account == null) return@loader null
                    if (account.membership == MembershipState.Inactive && account.membershipCheckedAtMs > 0) {
                        PlaybackDebugDiagnostics.audio(provider.storageKey, song.id, song.quality,
                            "route", "fantastic-confirmed-nonmember")
                        rememberMembership(MembershipState.Inactive)
                        return@loader null
                    }
                    val client = app.providerClient(provider)
                    PlaybackDebugDiagnostics.audio(provider.storageKey, song.id, song.quality, "membership", "request")
                    // Recheck direct access; a confirmed non-member already selected the server route.
                    val membership = try {
                        client.refreshMembership(account.accountId).membership.also {
                            PlaybackDebugDiagnostics.audio(provider.storageKey, song.id, song.quality,
                                "membership", "result-${it.name}")
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: ProviderAudioException) {
                        PlaybackDebugDiagnostics.audio(provider.storageKey, song.id, song.quality,
                            error.stage.name, "failure-${error.failure.name}", error.httpStatus, error.businessCode)
                        throw error
                    } catch (error: ProviderLoginException) {
                        PlaybackDebugDiagnostics.audio(provider.storageKey, song.id, song.quality,
                            "membership", "failure-${error.failure.name}", error.httpStatus, error.businessCode)
                        throw error.asAudioFailure(ProviderAudioStage.Membership)
                    } catch (_: Exception) {
                        PlaybackDebugDiagnostics.audio(provider.storageKey, song.id, song.quality,
                            "membership", "failure-protocol")
                        throw ProviderAudioException(provider, ProviderAudioStage.Membership, ProviderAudioFailure.Protocol)
                    }
                    if (!isCurrent()) {
                        PlaybackDebugDiagnostics.audio(provider.storageKey, song.id, song.quality,
                            "account", "failure-session-changed")
                        throw ProviderAudioException(provider, ProviderAudioStage.Account, ProviderAudioFailure.AccountChanged)
                    }
                    when (membership) {
                        MembershipState.Active -> {
                            PlaybackDebugDiagnostics.audio(provider.storageKey, song.id, song.quality,
                                "route", "direct-${provider.storageKey}")
                            val address = try {
                                client.resolveAudio(request.track, song.quality, account.accountId)
                            } catch (error: IOException) {
                                val fallback = song.source.losslessFallback(song.quality)
                                if (fallback == null || !error.audioQualityUnavailable()) throw error
                                PlaybackDebugDiagnostics.audio(provider.storageKey, song.id, song.quality,
                                    "quality", "fallback-$fallback")
                                client.resolveAudio(request.track, fallback, account.accountId)
                            }
                            rememberMembership(MembershipState.Active)
                            address
                        }
                        MembershipState.Inactive -> {
                            PlaybackDebugDiagnostics.audio(provider.storageKey, song.id, song.quality,
                                "route", "fantastic-confirmed-nonmember")
                            rememberMembership(MembershipState.Inactive)
                            null
                        }
                        MembershipState.Unknown -> {
                            PlaybackDebugDiagnostics.audio(provider.storageKey, song.id, song.quality,
                                "membership", "failure-unknown")
                            throw ProviderAudioException(provider, ProviderAudioStage.Membership, ProviderAudioFailure.Membership)
                        }
                    }
                },
            )
        }
        val audioSources = DefaultDataSource.Factory(this) {
            NativeAudioDataSource(app.audioHttp, app.netease, requests, providerAudioResolver, providerSessionCurrent, cache)
        }
        val mediaSources = DefaultMediaSourceFactory(DataSource.Factory {
            CachedAudioDataSource(cache, audioSources.createDataSource())
        }).setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy() {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorInfo): Long =
                if (loadErrorInfo.exception is AudioChanged) C.TIME_UNSET else super.getRetryDelayMsFor(loadErrorInfo)
        })
        val native = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSources)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        val apple = ApplePlaybackEngine(this, app.prefs, app.appleMediaClient, cache, app.downloads)
        val player = FantasticSessionPlayer(this, native, apple, app.prefs, app.downloads, cache, requests, app.providerAccounts)
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, player)
            .setSessionActivity(open)
            .setCallback(AccessCallback())
            .build()
        player.onCurrentAudioChanged = { audio ->
            // MediaMetadata equality ignores extras contents; use the session's explicit update channel.
            session?.setSessionExtras(Bundle().apply {
                if (audio != null) {
                    putString(AUDIO_MEDIA_ID, audio.mediaId)
                    putInt(AUDIO_QUEUE_INDEX, audio.queueIndex)
                    putInt(AUDIO_OCCURRENCE, audio.occurrence)
                    putString(AUDIO_LABEL, audio.label)
                    putString(AUDIO_DETAILS, audio.details)
                }
            })
        }
        player.restore()
    }

    /**
     * 只有本应用能设置队列和音源；通知、耳机、车机等控制器只负责传输控制。
     */
    @OptIn(UnstableApi::class)
    private inner class AccessCallback : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            if (isLocal(controller)) return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(SessionCommands.Builder().add(SELECT_QUALITY).build())
                .build()
            // A restored timeline can contain private library and recommendation entries.
            if (!controller.isTrusted) return MediaSession.ConnectionResult.reject()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailablePlayerCommands(REMOTE_COMMANDS)
                .setAvailableSessionCommands(SessionCommands.EMPTY)
                .build()
        }

        override fun onAddMediaItems(session: MediaSession, controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>): ListenableFuture<List<MediaItem>> {
            // Only source-tagged song metadata crosses into the service. Service owns all audio URIs.
            if (!isLocal(controller) || mediaItems.any { it.toTrack() == null }) {
                return Futures.immediateFailedFuture(IllegalArgumentException(BackendText.queueInvalid))
            }
            return Futures.immediateFuture(mediaItems)
        }

        override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
            val item = session.player.currentMediaItem
            val options = item?.toTrack()?.source?.qualities.orEmpty()
            val quality = args.getString("quality")
            val code = when {
                !isLocal(controller) -> SessionResult.RESULT_ERROR_PERMISSION_DENIED
                customCommand != SELECT_QUALITY -> SessionResult.RESULT_ERROR_NOT_SUPPORTED
                item == null || item.mediaId != args.getString("mediaId") || quality == null || options.none { it.id == quality } ->
                    SessionResult.RESULT_ERROR_BAD_VALUE
                else -> {
                    (session.player as FantasticSessionPlayer).selectQuality(quality)
                    SessionResult.RESULT_SUCCESS
                }
            }
            return Futures.immediateFuture(SessionResult(code))
        }

        private fun isLocal(controller: MediaSession.ControllerInfo) =
            controller.uid == applicationInfo.uid && controller.packageName == packageName
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) stopSelf()
    }

    companion object {
        internal val SELECT_QUALITY = SessionCommand("fantastic.selectQuality", Bundle.EMPTY)
        internal const val AUDIO_MEDIA_ID = "fantastic.audioMediaId"
        internal const val AUDIO_QUEUE_INDEX = "fantastic.audioQueueIndex"
        internal const val AUDIO_DETAILS = "fantastic.audioDetails"
        internal const val AUDIO_OCCURRENCE = "fantastic.audioOccurrence"
        internal const val AUDIO_LABEL = "fantastic.audioLabel"
        private val REMOTE_COMMANDS: Player.Commands = Player.Commands.Builder().addAll(
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_PREPARE,
            Player.COMMAND_STOP,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_TIMELINE,
            Player.COMMAND_GET_METADATA,
            Player.COMMAND_GET_AUDIO_ATTRIBUTES,
        ).build()
    }

    override fun onDestroy() {
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }
}

internal enum class NativeAudioRoute { Fantastic, Provider }

/** A resolver can finish after the corresponding media item is removed. It updates only its own request. */
internal class NativeAudioRequests {
    class Request(val uri: Uri, val song: NativeSong, val track: Track) {
        val audio = AtomicReference<NeteaseAudio?>()
        val actualProviderQuality = AtomicReference<String?>()
        val route = AtomicReference<NativeAudioRoute?>()
        val grant = NativeAudioGrant()
        @Volatile var forceResolve = false
        @Volatile var sharedSource: NativeSharedAudioSource? = null
            private set
        private var active = false
        private var prefetch = false
        private var closed = false

        fun replaceSource(source: NativeSharedAudioSource?) = synchronized(this) {
            if (closed) { source?.close(); return@synchronized }
            val previous = sharedSource
            sharedSource = source
            if (previous !== source) previous?.close()
            source?.select(active, prefetch)
        }

        fun select(selected: Boolean, greedy: Boolean = false) = synchronized(this) {
            if (closed) return@synchronized
            val nextPrefetch = selected && (prefetch || greedy)
            if (active == selected && prefetch == nextPrefetch) return@synchronized
            active = selected
            prefetch = nextPrefetch
            sharedSource?.select(active, prefetch)
        }

        fun close() = synchronized(this) {
            if (closed) return@synchronized
            closed = true
            grant.invalidate()
            sharedSource?.close()
            sharedSource = null
        }
    }

    private val requests = ConcurrentHashMap<String, Request>()
    private val selectionLock = Any()
    private var active: Request? = null

    fun add(key: String, request: Request) = synchronized(selectionLock) {
        requests.put(key, request)?.takeUnless { it === request }?.let { previous ->
            if (active === previous) active = null
            previous.close()
        }
    }

    fun get(key: String): Request? = requests[key]

    fun activate(key: String?, prefetch: Boolean = false) = synchronized(selectionLock) {
        val next = key?.let(requests::get)
        if (active !== next) {
            active?.select(false)
            active = next
        }
        next?.select(true, prefetch)
    }

    fun remove(key: String) = synchronized(selectionLock) {
        requests.remove(key)?.let { previous ->
            if (active === previous) active = null
            previous.close()
        }
    }

    fun clear() = synchronized(selectionLock) {
        active = null
        for (request in requests.values) request.close()
        requests.clear()
    }
}
