package io.github.kid141252010.fantastic.data

import android.os.Build
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.buffer
import okio.source
import java.io.ByteArrayInputStream
import java.io.IOException
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Direct, unofficial NetEase account transport; never uses the configured Fantastic service.
 * Membership and audio use the mobile EAPI contract without a device-attestation SDK.
 * Membership comes from account package codes and expiry, never profile or song flags.
 */
internal class NeteaseAccountClient(private val store: ProviderAccountStore) : ProviderWebAccountClient, ProviderOnlineLibraryAdapter {
    override val provider = MusicProvider.Netease
    override val source = Source.Netease
    internal val mobileUserAgent: String get() = EAPI_USER_AGENT
    private val mobileRequestContext by lazy {
        mapOf(
            "os" to "android",
            "osver" to Build.VERSION.RELEASE,
            "appver" to ANDROID_APP_VERSION,
            "buildver" to ANDROID_BUILD_VERSION,
            "versioncode" to ANDROID_VERSION_CODE,
            "channel" to "netease",
        )
    }

    override val supportsPlaylistTrackRemoval = true
    override val supportsPrivatePlaylistCreation = true

    // A separate client prevents ambient service cookies, interceptors, redirects or public caching.
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()
    // OkHttp can repeat a 503 + Retry-After: 0 even with connection retries disabled.
    private val managementWriteClient by lazy {
        client.newBuilder().addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (!response.isSuccessful) {
                val status = response.code
                val code = response.use {
                    try {
                        val body = json.parseToJsonElement(it.peekBody(4096).string()) as? JsonObject
                        (body?.get("code") as? JsonPrimitive)?.intOrNull
                    } catch (_: Exception) { null }
                }
                throw ProviderLoginException(
                    provider, "request",
                    if (code != null && code in VERIFICATION_CODES) ProviderLoginFailure.VerificationRequired else ProviderLoginFailure.Http,
                    httpStatus = status, businessCode = code,
                )
            }
            response
        }.build()
    }
    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()
    private val loginMutex = Mutex()
    private val loginStateLock = Any()
    private var pendingWebLogin: PendingWebLogin? = null

    override fun currentAccount(): OnlineAccountKey? {
        val generation = store.generation(provider)
        val session = store.session(provider) ?: return null
        if (generation != store.generation(provider) || store.session(provider)?.sessionId != session.sessionId) return null
        return OnlineAccountKey(source, session.accountId, generation, sessionId = session.sessionId)
    }
    internal fun requestCookieHeader(url: HttpUrl): String? {
        if (url.scheme != "https" || url.port != 443 || url.host !in API_HOSTS ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) return null
        val generation = store.generation(provider)
        val session = store.session(provider)
        val account = session?.let { Account(it, generation) }
        account?.let(::ensureAccount)
        val cookies = session?.let { stored ->
            decodeCookies(stored.credentials[COOKIE_KEY] ?: throw IOException("NetEase credentials are missing"))
        } ?: CookieBundle()
        if (session != null) requireAuthenticationCookie(cookies)
        val header = cookies.header(url, mobileRequestContext).takeIf(String::isNotBlank)
        account?.let(::ensureAccount)
        return header
    }

    /** Only public metadata reads. The temporary cookie bundle never writes back to the account store. */
    internal suspend fun catalogRead(path: String, params: JsonObject, expected: OnlineAccountKey?): JsonObject {
        val mode = when {
            path == "/api/search/hot" || path == "/api/search/suggest/web" || CATALOG_ALBUM_PATH.matches(path) -> Mode.Weapi
            path == "/api/v3/song/detail" || path == "/api/v6/playlist/detail" ||
                path == "/api/artist/head/info/get" || path == "/api/v1/artist/songs" ||
                path == "/api/search/voicelist/get" || path == "/api/djradio/v3/get" ||
                path == "/api/v1/dj/program/byradio" || path == "/api/dj/program/detail" -> Mode.Eapi
            else -> throw IllegalArgumentException(BackendText.neteaseIdInvalid)
        }
        fun checkAccount() {
            if (expected != currentAccount()) throw CancellationException("NetEase catalog account changed")
        }
        checkAccount()
        val cookies = store.session(provider)?.credentials?.get(COOKIE_KEY)?.let {
            try {
                decodeCookies(it).also(::requireAuthenticationCookie)
            } catch (_: IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        checkAccount()
        val response = request(path, params, cookies ?: CookieBundle(), mode)
        checkAccount()
        val result = if (cookies != null && response.code() == 301) {
            request(path, params, CookieBundle(), mode).also { checkAccount() }
        } else response
        checkCatalogCode(result.code())
        return result
    }

    internal fun checkCatalogCode(code: Int) {
        if (code != 200) throw CatalogRejected()
    }

    private fun ensureOnlineAccount(key: OnlineAccountKey) {
        if (key != currentAccount()) throw IOException("NetEase online library account changed")
    }

    private suspend fun onlineAccount(key: OnlineAccountKey): Account {
        ensureOnlineAccount(key)
        val account = authenticatedAccount(validId(key.accountId))
        ensureOnlineAccount(key)
        ensureAccount(account)
        return account
    }

    override suspend fun writablePlaylists(account: OnlineAccountKey): List<OnlineLibraryResource> = withContext(Dispatchers.IO) {
        val authenticated = onlineAccount(account)
        val now = System.currentTimeMillis()
        userPlaylists(authenticated).mapNotNull { playlist ->
            val owner = playlist.objectField("creator").text("userId")
            if (owner != account.accountId || playlist.optionalNonnegativeLong("specialType") != 0L) null
            else {
                requirePlaylistOwner(playlist, account.accountId)
                playlistResource(playlist, favorite = false, now = now)
            }
        }.also { ensureOnlineAccount(account) }
    }

    override suspend fun inspectResource(
        account: OnlineAccountKey, kind: OnlineResourceKind, id: String,
    ): OnlineLibraryManagementState? = withContext(Dispatchers.IO) {
        try {
            inspectManagementResource(onlineAccount(account), kind, validId(id)).also { ensureOnlineAccount(account) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw writeFailure(account, OnlineLibraryStage.ResolveTarget, error)
        }
    }

    private suspend fun inspectManagementResource(
        account: Account, kind: OnlineResourceKind, id: String,
    ): OnlineLibraryManagementState {
        val now = System.currentTimeMillis()
        return when (kind) {
            OnlineResourceKind.Playlist -> {
                val listed = userPlaylists(account).singleOrNull { it.text("id") == id }
                val detail = libraryPlaylist(account, id, Mode.Eapi)
                val owner = validId(detail.objectField("creator").text("userId")) == account.session.accountId
                if (owner) requirePlaylistOwner(detail, account.session.accountId)
                if (listed != null) {
                    if (validId(listed.objectField("creator").text("userId")) !=
                        validId(detail.objectField("creator").text("userId"))) protocolError()
                    if (owner) requirePlaylistOwner(listed, account.session.accountId)
                }
                val specialType = detail.nonnegativeLong("specialType")
                if (listed != null && listed.optionalNonnegativeLong("specialType") != specialType) protocolError()
                val writable = owner && listed != null && specialType == 0L
                val privacy = detail.optionalNonnegativeLong("privacy")
                val isPrivate = when (privacy) { 0L -> false; 10L -> true; else -> null }
                val collected = !owner && listed != null
                OnlineLibraryManagementState(
                    resource = playlistResource(detail, owner && specialType == 5L || collected, now).copy(libraryMember = listed != null),
                    canDelete = writable, canRename = writable,
                    // Public source proves only private -> public; never infer the reverse.
                    canSetPrivacy = writable && isPrivate == true, isPrivate = isPrivate,
                    canMakePrivate = false, canMakePublic = writable && isPrivate == true,
                    canRemoveTracks = writable, canSetFavorite = !owner,
                )
            }
            OnlineResourceKind.Song -> {
                val song = songDetails(account, listOf(id)).getValue(id)
                val track = song.track(account.session.accountId)
                val favorite = id in favoriteIds(account)
                val artists = song.arrayField("ar").map { it.objectValue() }
                OnlineLibraryManagementState(
                    resource = OnlineLibraryResource(
                        kind = kind, remoteId = id, catalogId = id, title = track.title,
                        artist = track.artist, album = track.album, artwork = track.artworkTemplate,
                        durationMs = track.durationMs, artistId = track.artistId, albumId = track.albumId,
                        albumArtist = track.albumArtist, discNumber = track.discNumber, trackNumber = track.trackNumber,
                        artistIds = artists.mapNotNull { it.optionalId("id") },
                        artistNames = artists.map { it.requiredName("name") },
                        favorite = favorite, libraryMember = favorite, writeId = id, observedAtMs = now,
                    ),
                    canSetFavorite = true,
                )
            }
            OnlineResourceKind.Album, OnlineResourceKind.Artist -> {
                val album = kind == OnlineResourceKind.Album
                val listed = libraryPages(account, if (album) ALBUM_SUBLIST_PATH else ARTIST_SUBLIST_PATH, "data")
                    .singleOrNull { it.text("id") == id }
                val detail = listed ?: accountRequest(
                    account, if (album) "/api/v1/album/$id" else "/api/v1/artist/$id",
                    JsonObject(emptyMap()), Mode.Weapi,
                ).objectField(if (album) "album" else "artist")
                if (validId(detail.text("id")) != id) protocolError()
                val artists = if (album) detail.arrayField("artists").map { it.objectValue() } else emptyList()
                val artistIds = artists.mapNotNull { it.optionalId("id") }
                OnlineLibraryManagementState(
                    resource = OnlineLibraryResource(
                        kind = kind, remoteId = id, catalogId = id, title = detail.requiredName("name"),
                        artist = artists.joinToString(" / ") { it.requiredName("name") },
                        artwork = artwork(detail.optionalText("picUrl")), artistId = artistIds.firstOrNull().orEmpty(),
                        artistIds = artistIds, artistNames = artists.map { it.requiredName("name") },
                        favorite = listed != null, libraryMember = listed != null, writeId = id, observedAtMs = now,
                    ),
                    canSetFavorite = true,
                )
            }
        }
    }

    override suspend fun mutateResource(
        account: OnlineAccountKey, kind: OnlineResourceKind, id: String, mutation: OnlineLibraryMutation,
    ) = withContext(Dispatchers.IO) {
        var stage = OnlineLibraryStage.ResolveTarget
        try {
            val resourceId = validId(id)
            val bound = onlineAccount(account)
            val before = inspectManagementResource(bound, kind, resourceId)
            val action = mutation.action
            val permitted = when (action) {
                OnlineLibraryAction.Delete -> before.canDelete
                OnlineLibraryAction.Rename -> before.canRename
                OnlineLibraryAction.MakePrivate -> before.canMakePrivate
                OnlineLibraryAction.MakePublic -> before.canMakePublic
                OnlineLibraryAction.Favorite, OnlineLibraryAction.Unfavorite -> before.canSetFavorite
                OnlineLibraryAction.AddToLibrary -> before.canAddToLibrary
                OnlineLibraryAction.RemoveTracks -> before.canRemoveTracks
            }
            if (!permitted) managementTargetRejected()
            if (action == OnlineLibraryAction.Rename) validatePlaylistName(mutation.name)
            val removedIds = if (action == OnlineLibraryAction.RemoveTracks) {
                require(mutation.tracks.isNotEmpty() && mutation.tracks.size <= MAX_PLAYLIST_TRACKS)
                writeTrackIds(account, mutation.tracks)
            } else emptyList()
            // Read the complete owned target, not cached positional occurrences.
            val existingIds = if (removedIds.isNotEmpty()) readVerifiedTargetIds(bound, resourceId, false).toHashSet()
                else emptySet()
            val targetFavorite = action == OnlineLibraryAction.Favorite
            val alreadyApplied = when (action) {
                OnlineLibraryAction.Rename -> before.resource.title == mutation.name
                OnlineLibraryAction.Favorite, OnlineLibraryAction.Unfavorite -> before.resource.favorite == targetFavorite
                OnlineLibraryAction.RemoveTracks -> removedIds.none { it in existingIds }
                else -> false
            }
            if (alreadyApplied) {
                ensureOnlineAccount(account)
                return@withContext
            }
            stage = OnlineLibraryStage.WriteTracks
            // No retry, re-encryption fallback or resend after an ambiguous timeout.
            if (action == OnlineLibraryAction.RemoveTracks) {
                val presentIds = removedIds.filter { it in existingIds }
                for (batch in presentIds.chunked(LIBRARY_WRITE_BATCH)) {
                    ensureOnlineAccount(account)
                    accountRequest(bound, PLAYLIST_ADD_PATH, buildJsonObject {
                        put("op", "del"); put("pid", resourceId)
                        put("trackIds", JsonArray(batch.map { JsonPrimitive(it) }).toString()); put("imme", "true")
                    }, Mode.Eapi, managementWrite = true)
                    ensureOnlineAccount(account)
                }
            } else {
                val path: String
                val mode: Mode
                val data = buildJsonObject {
                    when (action) {
                        OnlineLibraryAction.Delete -> put("ids", "[$resourceId]")
                        OnlineLibraryAction.Rename -> { put("id", resourceId); put("name", mutation.name) }
                        OnlineLibraryAction.MakePublic -> { put("id", resourceId); put("privacy", 0) }
                        OnlineLibraryAction.Favorite, OnlineLibraryAction.Unfavorite -> when (kind) {
                            OnlineResourceKind.Song -> {
                                put("alg", "itembased"); put("trackId", resourceId); put("like", targetFavorite); put("time", "3")
                            }
                            OnlineResourceKind.Artist -> { put("artistId", resourceId); put("artistIds", "[$resourceId]") }
                            else -> put("id", resourceId)
                        }
                        else -> managementTargetRejected()
                    }
                }
                when (action) {
                    OnlineLibraryAction.Delete -> { path = PLAYLIST_DELETE_PATH; mode = Mode.Weapi }
                    OnlineLibraryAction.Rename -> { path = PLAYLIST_RENAME_PATH; mode = Mode.Eapi }
                    OnlineLibraryAction.MakePublic -> { path = PLAYLIST_PRIVACY_PATH; mode = Mode.Eapi }
                    OnlineLibraryAction.Favorite, OnlineLibraryAction.Unfavorite -> {
                        val suffix = if (targetFavorite) "sub" else "unsub"
                        path = when (kind) {
                            OnlineResourceKind.Song -> SONG_LIKE_PATH
                            OnlineResourceKind.Album -> "/api/album/$suffix"
                            OnlineResourceKind.Artist -> "/api/artist/$suffix"
                            OnlineResourceKind.Playlist -> if (targetFavorite) PLAYLIST_SUBSCRIBE_PATH else PLAYLIST_UNSUBSCRIBE_PATH
                        }
                        mode = if (kind == OnlineResourceKind.Playlist) Mode.Eapi else Mode.Weapi
                    }
                    else -> managementTargetRejected()
                }
                ensureOnlineAccount(account)
                accountRequest(bound, path, data, mode, managementWrite = true)
                ensureOnlineAccount(account)
            }
            stage = OnlineLibraryStage.VerifyTracks
            val verified = when (action) {
                OnlineLibraryAction.Delete -> userPlaylists(bound).none { it.text("id") == resourceId }
                OnlineLibraryAction.RemoveTracks -> {
                    val remaining = readVerifiedTargetIds(bound, resourceId, false).toHashSet()
                    removedIds.none { it in remaining }
                }
                else -> {
                    val after = inspectManagementResource(bound, kind, resourceId)
                    when (action) {
                        OnlineLibraryAction.Rename -> after.resource.title == mutation.name
                        OnlineLibraryAction.MakePublic -> after.isPrivate == false
                        OnlineLibraryAction.Favorite, OnlineLibraryAction.Unfavorite -> after.resource.favorite == targetFavorite
                        else -> false
                    }
                }
            }
            ensureOnlineAccount(account)
            if (!verified) throw OnlineLibraryException(stage, OnlineLibraryFailureReason.Incomplete)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw writeFailure(account, stage, error)
        }
    }

    private fun managementTargetRejected(): Nothing =
        throw OnlineLibraryException(OnlineLibraryStage.ResolveTarget, OnlineLibraryFailureReason.TargetRejected)

    override suspend fun read(policy: OnlineSyncPolicy): OnlineLibraryReadResult = withContext(Dispatchers.IO) {
        require(policy.enabled) { "NetEase online sync is disabled" }
        val account = onlineAccount(policy.account)
        val scope = policy.scope
        val selected = scope.ids.map(::validId).toHashSet()
        val resources = LinkedHashMap<String, OnlineLibraryResource>()
        val occurrences = ArrayList<OnlinePlaylistOccurrence>()
        val now = System.currentTimeMillis()
        fun add(resource: OnlineLibraryResource) {
            val previous = resources[resource.key]
            resources[resource.key] = if (previous == null) resource else resource.copy(
                favorite = previous.favorite || resource.favorite,
                libraryMember = previous.libraryMember || resource.libraryMember,
            )
            if (resources.size > MAX_LIBRARY_RESOURCES) incompleteLibrary()
        }
        fun accepts(track: Track, artists: List<String>): Boolean = when (scope.type) {
            OnlineSyncScopeType.Artists -> selected.isEmpty() || artists.any { it in selected }
            OnlineSyncScopeType.Albums -> selected.isEmpty() || track.albumId in selected
            OnlineSyncScopeType.Songs -> selected.isEmpty() || track.id in selected
            else -> true
        }
        fun addSong(song: JsonObject, favorite: Boolean = false, libraryMember: Boolean = false): Boolean {
            val track = song.track(account.session.accountId)
            val artists = song.arrayField("ar").map { it.objectValue() }
            val artistIds = artists.mapNotNull { it.optionalId("id") }
            if (!accepts(track, artistIds)) return false
            add(OnlineLibraryResource(
                kind = OnlineResourceKind.Song, remoteId = track.id, catalogId = track.id,
                title = track.title, artist = track.artist, album = track.album,
                artwork = track.artworkTemplate, durationMs = track.durationMs,
                artistId = track.artistId, albumId = track.albumId,
                albumArtist = track.albumArtist, discNumber = track.discNumber, trackNumber = track.trackNumber,
                artistIds = artistIds, artistNames = artists.map { it.requiredName("name") },
                favorite = favorite, libraryMember = libraryMember, writeId = track.id, observedAtMs = now,
            ))
            for (artist in artists) artist.optionalId("id")?.let { id ->
                add(OnlineLibraryResource(
                    kind = OnlineResourceKind.Artist, remoteId = id, title = artist.requiredName("name"),
                    observedAtMs = now,
                ))
            }
            val album = song.objectField("al")
            album.optionalId("id")?.let { id ->
                add(OnlineLibraryResource(
                    kind = OnlineResourceKind.Album, remoteId = id,
                    title = album.requiredName("name"), artist = track.artist,
                    artistId = track.artistId, artistIds = artistIds,
                    artistNames = artists.map { it.requiredName("name") },
                    artwork = artwork(album.optionalText("picUrl")), observedAtMs = now,
                ))
            }
            return true
        }

        val playlists = userPlaylists(account)
        val favoritePlaylist = favoritePlaylist(playlists, account.session.accountId)
        val favoriteIds = favoriteIds(account)
        if (favoritePlaylist.nonnegativeLong("trackCount") != favoriteIds.size.toLong()) incompleteLibrary()
        val favorites = favoriteIds.toHashSet()
        val artists = if (scope.type in setOf(OnlineSyncScopeType.All, OnlineSyncScopeType.Artists, OnlineSyncScopeType.Favorites)) {
            libraryPages(account, ARTIST_SUBLIST_PATH, "data")
        } else emptyList()
        val albums = if (scope.type != OnlineSyncScopeType.Playlists) {
            libraryPages(account, ALBUM_SUBLIST_PATH, "data")
        } else emptyList()
        for (artist in artists) {
            val id = validId(artist.text("id"))
            if (scope.type == OnlineSyncScopeType.Artists && selected.isNotEmpty() && id !in selected) continue
            add(OnlineLibraryResource(
                kind = OnlineResourceKind.Artist, remoteId = id, title = artist.requiredName("name"),
                artwork = artwork(artist.optionalText("picUrl")), favorite = true,
                libraryMember = true, observedAtMs = now,
            ))
        }
        for (album in albums) {
            val id = validId(album.text("id"))
            if (scope.type == OnlineSyncScopeType.Albums && selected.isNotEmpty() && id !in selected) continue
            val albumArtists = album.arrayField("artists").map { it.objectValue() }
            val artistIds = albumArtists.mapNotNull { it.optionalId("id") }
            add(OnlineLibraryResource(
                kind = OnlineResourceKind.Album, remoteId = id, title = album.requiredName("name"),
                artist = albumArtists.joinToString(" / ") { it.requiredName("name") },
                artistId = artistIds.firstOrNull().orEmpty(), artistIds = artistIds,
                artistNames = albumArtists.map { it.requiredName("name") },
                artwork = artwork(album.optionalText("picUrl")), favorite = true,
                libraryMember = true, observedAtMs = now,
            ))
            for (song in albumSongs(account, id)) {
                val songId = validId(song.text("id"))
                val isFavorite = songId in favorites
                addSong(song, favorite = isFavorite, libraryMember = true)
            }
        }
        for (playlist in playlists) {
            val id = validId(playlist.text("id"))
            val favorite = id == favoritePlaylist.text("id")
            add(playlistResource(playlist, favorite, now))
            val loadSongs = when (scope.type) {
                OnlineSyncScopeType.All, OnlineSyncScopeType.Artists, OnlineSyncScopeType.Albums, OnlineSyncScopeType.Songs -> true
                OnlineSyncScopeType.Playlists -> selected.isEmpty() || id in selected
                OnlineSyncScopeType.Favorites -> favorite
            }
            if (!loadSongs) continue
            val detail = libraryPlaylist(account, id, Mode.Eapi)
            if (playlist.nonnegativeLong("trackCount") != detail.nonnegativeLong("trackCount")) incompleteLibrary()
            val ids = playlistIds(detail)
            if (favorite && (ids.size != favoriteIds.size || ids.toHashSet() != favorites)) incompleteLibrary()
            val songs = songDetails(account, ids)
            ids.forEachIndexed { position, songId ->
                if (addSong(songs.getValue(songId), songId in favorites, songId in favorites)) {
                    occurrences += OnlinePlaylistOccurrence(id, "position:$position", songId, position)
                    if (occurrences.size > MAX_LIBRARY_OCCURRENCES) incompleteLibrary()
                }
            }
        }
        val librarySongs = when (scope.type) {
            OnlineSyncScopeType.All, OnlineSyncScopeType.Artists, OnlineSyncScopeType.Albums, OnlineSyncScopeType.Favorites -> favoriteIds
            OnlineSyncScopeType.Songs -> favoriteIds.filter { selected.isEmpty() || it in selected }
            else -> emptyList()
        }
        val favoriteDetails = songDetails(account, librarySongs.distinct())
        for ((id, song) in favoriteDetails) {
            val favorite = id in favorites
            addSong(song, favorite = favorite, libraryMember = favorite)
        }
        ensureOnlineAccount(policy.account)
        ensureAccount(account)
        OnlineLibraryReadResult(resources.values.toList(), occurrences, complete = true)
    }

    override fun validatePlaylistName(name: String) {
        if (name.isBlank() || name != name.trim() || name.length > MAX_PLAYLIST_NAME ||
            name.any { it.code < 0x20 || it.code in 0x7f..0x9f }) {
            throw OnlineLibraryException(OnlineLibraryStage.WritePreflight, OnlineLibraryFailureReason.InvalidInput)
        }
    }

    override suspend fun createPlaylist(
        account: OnlineAccountKey, name: String, isPrivate: Boolean,
    ): OnlineLibraryResource = withContext(Dispatchers.IO) {
        validatePlaylistName(name)
        var stage = OnlineLibraryStage.CreatePlaylist
        var createdPlaylistId: String? = null
        try {
            val bound = onlineAccount(account)
            // A timeout is ambiguous. Neither transport nor this operation retries creation.
            val created = accountRequest(bound, PLAYLIST_CREATE_PATH, buildJsonObject {
                put("name", name); put("privacy", if (isPrivate) "10" else "0"); put("type", "NORMAL")
            }, Mode.Weapi, managementWrite = true).objectField("playlist")
            val id = validId(created.text("id"))
            createdPlaylistId = id
            stage = OnlineLibraryStage.ResolveTarget
            val listed = userPlaylists(bound).singleOrNull { it.text("id") == id } ?: incompleteLibrary()
            requirePlaylistOwner(listed, account.accountId)
            val detail = libraryPlaylist(bound, id, Mode.Weapi)
            requirePlaylistOwner(detail, account.accountId)
            if (listed.requiredName("name") != name || detail.requiredName("name") != name) protocolError()
            val privacy = if (isPrivate) 10L else 0L
            if (listed.optionalNonnegativeLong("specialType") != 0L || detail.optionalNonnegativeLong("specialType") != 0L ||
                listed.optionalNonnegativeLong("privacy") != privacy || detail.optionalNonnegativeLong("privacy") != privacy) {
                protocolError()
            }
            ensureOnlineAccount(account)
            playlistResource(detail, favorite = false, now = System.currentTimeMillis())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val failure = writeFailure(account, stage, error)
            throw OnlineLibraryException(failure.stage, failure.reason, failure.numericCode,
                createdPlaylistId ?: failure.createdPlaylistId)
        }
    }

    override suspend fun addTracks(
        account: OnlineAccountKey, target: OnlineWriteTarget, tracks: List<Track>,
    ): OnlineWriteReceipt = withContext(Dispatchers.IO) {
        var stage = OnlineLibraryStage.ResolveTarget
        try {
            require(tracks.size <= MAX_ONLINE_WRITE_TRACKS)
            val ids = writeTrackIds(account, tracks)
            val bound = onlineAccount(account)
            val (targetId, favorites) = resolveWriteTarget(bound, target)
            val existing = readVerifiedTargetIds(bound, targetId, favorites).toHashSet()
            val missing = ids.filterNot { it in existing }
            if (missing.isEmpty()) {
                ensureOnlineAccount(account)
                return@withContext OnlineWriteReceipt(ids)
            }
            // Only members that need a write require authenticated numeric song details.
            stage = OnlineLibraryStage.ResolveTracks
            songDetails(bound, missing)
            stage = OnlineLibraryStage.WriteTracks
            var diagnostics = emptyList<String>()
            try {
                // The owned favorites playlist accepts the same Web playlist operation.
                for (batch in missing.chunked(LIBRARY_WRITE_BATCH)) accountRequest(bound, PLAYLIST_ADD_PATH, buildJsonObject {
                    put("op", "add"); put("pid", targetId)
                    put("trackIds", JsonArray(batch.map { JsonPrimitive(it) }).toString()); put("imme", "true")
                }, Mode.Weapi)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // No resend or alternative encryption/profile: preserve the original failure.
                if (error is OnlineLibraryException && error.reason == OnlineLibraryFailureReason.Storage) throw error
                diagnostics = savedOnlineWriteDiagnostics(writeDiagnostics(account, stage, error) +
                    writeDiagnostics(account, if (favorites) OnlineLibraryStage.FavoritePlaylistWriteContract else OnlineLibraryStage.WebWriteContract, error))
            }
            stage = OnlineLibraryStage.VerifyTracks
            val present = try {
                readVerifiedTargetIds(bound, targetId, favorites).toHashSet().also { ensureOnlineAccount(account) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                return@withContext OnlineWriteReceipt(emptyList(), ids,
                    savedOnlineWriteDiagnostics(diagnostics + writeDiagnostics(account, stage, error)))
            }
            val unconfirmed = ids.filterNot { it in present }
            diagnostics = if (unconfirmed.isEmpty()) emptyList() else savedOnlineWriteDiagnostics(diagnostics +
                OnlineLibraryException(stage, OnlineLibraryFailureReason.Incomplete).diagnostic)
            OnlineWriteReceipt(ids.filter { it in present }, unconfirmed, diagnostics)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw writeFailure(account, stage, error)
        }
    }

    override suspend fun verifyTracks(
        account: OnlineAccountKey, target: OnlineWriteTarget, tracks: List<Track>,
    ): OnlineWriteReceipt = withContext(Dispatchers.IO) {
        var stage = OnlineLibraryStage.ResolveTarget
        try {
            val ids = writeTrackIds(account, tracks)
            val bound = onlineAccount(account)
            val (targetId, favorites) = resolveWriteTarget(bound, target)
            stage = OnlineLibraryStage.VerifyTracks
            val present = readVerifiedTargetIds(bound, targetId, favorites).toHashSet()
            ensureOnlineAccount(account)
            val unconfirmed = ids.filterNot { it in present }
            OnlineWriteReceipt(ids.filter { it in present }, unconfirmed)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw writeFailure(account, stage, error)
        }
    }

    private fun writeTrackIds(account: OnlineAccountKey, tracks: List<Track>): List<String> = tracks.map { track ->
        require(track.source == source && (track.providerAccountId == null || track.providerAccountId == account.accountId))
        validId(track.id)
    }.distinct()

    private suspend fun resolveWriteTarget(account: Account, target: OnlineWriteTarget): Pair<String, Boolean> {
        if (target.kind == OnlineWriteTargetKind.Library) {
            throw OnlineLibraryException(OnlineLibraryStage.ResolveTarget, OnlineLibraryFailureReason.TargetRejected)
        }
        val playlists = userPlaylists(account)
        val favorites = target.kind == OnlineWriteTargetKind.Favorites
        val id = if (favorites) {
            require(target.playlistId.isEmpty())
            validId(favoritePlaylist(playlists, account.session.accountId).text("id"))
        } else validId(target.playlistId)
        val listed = playlists.singleOrNull { it.text("id") == id }
            ?: throw OnlineLibraryException(OnlineLibraryStage.ResolveTarget, OnlineLibraryFailureReason.TargetRejected)
        requirePlaylistOwner(listed, account.session.accountId)
        return id to favorites
    }

    private suspend fun readVerifiedTargetIds(account: Account, playlistId: String, favorites: Boolean): List<String> {
        ensureAccount(account)
        val playlist = libraryPlaylist(account, playlistId, Mode.Weapi)
        requirePlaylistOwner(playlist, account.session.accountId)
        val ids = playlistIds(playlist)
        if (favorites) {
            val liked = favoriteIds(account)
            if (ids.size != liked.size || ids.toHashSet() != liked.toHashSet()) incompleteLibrary()
        }
        ensureAccount(account)
        return ids
    }

    private fun writeFailure(account: OnlineAccountKey, stage: OnlineLibraryStage, error: Exception): OnlineLibraryException {
        val reason = when {
            currentAccount() != account -> OnlineLibraryFailureReason.AccountChanged
            error is OnlineLibraryException -> error.reason
            error is ProviderLoginException -> when (error.failure) {
                ProviderLoginFailure.Network -> OnlineLibraryFailureReason.Transport
                ProviderLoginFailure.Http -> OnlineLibraryFailureReason.Http
                ProviderLoginFailure.Protocol -> OnlineLibraryFailureReason.Malformed
                ProviderLoginFailure.VerificationRequired -> OnlineLibraryFailureReason.VerificationRequired
                ProviderLoginFailure.Rejected ->
                    if (error.businessCode != null) OnlineLibraryFailureReason.Business else OnlineLibraryFailureReason.Authentication
                ProviderLoginFailure.Expired -> OnlineLibraryFailureReason.Authentication
                ProviderLoginFailure.InvalidInput -> OnlineLibraryFailureReason.InvalidInput
            }
            error is IOException || error is IllegalArgumentException || error is ClassCastException -> OnlineLibraryFailureReason.Malformed
            else -> OnlineLibraryFailureReason.Unexpected
        }
        val numericCode = when {
            error is OnlineLibraryException -> error.numericCode
            error is ProviderLoginException && reason == OnlineLibraryFailureReason.Http -> error.httpStatus?.toLong()
            error is ProviderLoginException && (reason == OnlineLibraryFailureReason.Business ||
                reason == OnlineLibraryFailureReason.VerificationRequired) -> error.businessCode?.toLong()
            else -> null
        }?.takeIf { reason == OnlineLibraryFailureReason.Http || reason == OnlineLibraryFailureReason.Business ||
            reason == OnlineLibraryFailureReason.VerificationRequired }
        return OnlineLibraryException(stage, reason, numericCode, (error as? OnlineLibraryException)?.createdPlaylistId)
    }

    private fun writeDiagnostics(account: OnlineAccountKey, stage: OnlineLibraryStage, error: Exception): List<String> {
        val failure = writeFailure(account, stage, error)
        if (failure.reason == OnlineLibraryFailureReason.AccountChanged) throw failure
        val diagnostics = mutableListOf(failure.diagnostic)
        if (error is ProviderLoginException) {
            error.httpStatus?.let { diagnostics += OnlineLibraryException(stage, OnlineLibraryFailureReason.Http, it.toLong()).diagnostic }
            error.businessCode?.let { diagnostics += OnlineLibraryException(stage, OnlineLibraryFailureReason.Business, it.toLong()).diagnostic }
        }
        return savedOnlineWriteDiagnostics(diagnostics)
    }

    private suspend fun userPlaylists(account: Account): List<JsonObject> =
        libraryPages(account, USER_PLAYLIST_PATH, "playlist", buildJsonObject {
            put("uid", account.session.accountId); put("includeVideo", true)
        })

    private suspend fun libraryPages(
        account: Account, path: String, field: String, extra: JsonObject = JsonObject(emptyMap()),
    ): List<JsonObject> {
        val result = ArrayList<JsonObject>()
        val seen = HashSet<String>()
        var expectedTotal: Long? = null
        for (page in 0 until MAX_LIBRARY_PAGES) {
            val response = accountRequest(account, path, JsonObject(extra + buildJsonObject {
                put("limit", LIBRARY_PAGE_SIZE); put("offset", result.size)
                if (path != USER_PLAYLIST_PATH) put("total", true)
            }), Mode.Weapi)
            val items = response.arrayField(field).map { it.objectValue() }
            if (items.size > LIBRARY_PAGE_SIZE) incompleteLibrary()
            for (item in items) if (!seen.add(validId(item.text("id")))) incompleteLibrary()
            result.addAll(items)
            if (result.size > MAX_LIBRARY_RESOURCES) incompleteLibrary()
            val total = when {
                response["count"] != null -> response.nonnegativeLong("count")
                else -> null
            }
            if (total != null) {
                if (total > MAX_LIBRARY_RESOURCES || expectedTotal != null && expectedTotal != total) incompleteLibrary()
                expectedTotal = total
                if (result.size.toLong() > total) incompleteLibrary()
            }
            val more = when {
                response["more"] != null -> response.libraryBoolean("more")
                response["hasMore"] != null -> response.libraryBoolean("hasMore")
                else -> null
            }
            if (more == false) {
                if (expectedTotal != null && result.size.toLong() != expectedTotal) incompleteLibrary()
                return result
            }
            if (more == null && expectedTotal != null && result.size.toLong() == expectedTotal) return result
            if (more == null && expectedTotal == null || items.isEmpty()) incompleteLibrary()
        }
        incompleteLibrary()
    }

    private fun favoritePlaylist(playlists: List<JsonObject>, accountId: String): JsonObject =
        playlists.singleOrNull {
            it.optionalNonnegativeLong("specialType") == 5L && it.objectField("creator").text("userId") == accountId
        } ?: throw IOException("NetEase favorites playlist identity is unavailable")

    private suspend fun favoriteIds(account: Account): List<String> {
        val response = accountRequest(account, FAVORITE_IDS_PATH, buildJsonObject { put("uid", account.session.accountId) }, Mode.Eapi)
        val ids = response.arrayField("ids").map { value -> validId((value as? JsonPrimitive)?.content ?: protocolError()) }
        if (ids.size > MAX_PLAYLIST_TRACKS || ids.size != ids.toHashSet().size) incompleteLibrary()
        return ids
    }

    private suspend fun libraryPlaylist(account: Account, id: String, mode: Mode): JsonObject {
        val playlist = accountRequest(account, "/api/v6/playlist/detail", buildJsonObject {
            put("id", validId(id)); put("n", MAX_PLAYLIST_TRACKS); put("s", 8)
        }, mode).objectField("playlist")
        if (validId(playlist.text("id")) != id) protocolError()
        playlistIds(playlist)
        return playlist
    }

    private fun playlistIds(playlist: JsonObject): List<String> {
        val ids = playlist.arrayField("trackIds").map { validId(it.objectValue().text("id")) }
        if (ids.size > MAX_PLAYLIST_TRACKS || playlist.nonnegativeLong("trackCount") != ids.size.toLong()) incompleteLibrary()
        return ids
    }

    private suspend fun songDetails(account: Account, ids: List<String>): Map<String, JsonObject> {
        val songs = LinkedHashMap<String, JsonObject>()
        for (batch in ids.distinct().chunked(1000)) {
            val requested = batch.toHashSet()
            val response = accountRequest(account, "/api/v3/song/detail", buildJsonObject {
                put("c", JsonArray(batch.map { buildJsonObject { put("id", validId(it).toLong()) } }).toString())
            }, Mode.Weapi)
            for (entry in response.arrayField("songs")) {
                val song = entry.objectValue()
                val id = validId(song.text("id"))
                if (id !in requested || songs.put(id, song) != null) protocolError()
                song.track(account.session.accountId)
            }
            if (batch.any { it !in songs }) incompleteLibrary()
        }
        return songs
    }

    private suspend fun albumSongs(account: Account, id: String): List<JsonObject> {
        val response = accountRequest(account, "/api/v1/album/${validId(id)}", JsonObject(emptyMap()), Mode.Weapi)
        val album = response.objectField("album")
        if (validId(album.text("id")) != id) protocolError()
        val songs = response.arrayField("songs").map { it.objectValue() }
        if (songs.size > MAX_PLAYLIST_TRACKS || album.nonnegativeLong("size") != songs.size.toLong()) incompleteLibrary()
        val seen = HashSet<String>()
        for (song in songs) {
            if (!seen.add(validId(song.text("id"))) || validId(song.objectField("al").text("id")) != id) protocolError()
        }
        return songs
    }

    private fun requirePlaylistOwner(playlist: JsonObject, accountId: String) {
        if (validId(playlist.objectField("creator").text("userId")) != accountId) {
            throw OnlineLibraryException(OnlineLibraryStage.ResolveTarget, OnlineLibraryFailureReason.TargetRejected)
        }
        playlist.optionalId("userId")?.let {
            if (it != accountId) throw OnlineLibraryException(OnlineLibraryStage.ResolveTarget, OnlineLibraryFailureReason.TargetRejected)
        }
    }

    private fun playlistResource(playlist: JsonObject, favorite: Boolean, now: Long): OnlineLibraryResource = OnlineLibraryResource(
        kind = OnlineResourceKind.Playlist, remoteId = validId(playlist.text("id")),
        title = playlist.requiredName("name"), artist = playlist.objectField("creator").optionalText("nickname").orEmpty(),
        artwork = artwork(playlist.optionalText("coverImgUrl")), favorite = favorite, libraryMember = true, observedAtMs = now,
    )

    private fun JsonObject.libraryBoolean(name: String): Boolean = when ((this[name] as? JsonPrimitive)?.content) {
        "true" -> true
        "false" -> false
        else -> protocolError()
    }

    private fun incompleteLibrary(): Nothing = throw OnlineLibraryException(OnlineLibraryStage.Read, OnlineLibraryFailureReason.Incomplete)


    override suspend fun beginWebLogin(mode: ProviderWebLoginMode): ProviderWebLoginChallenge = loginOperation("web_create") {
        loginMutex.withLock {
            val pending = PendingWebLogin(UUID.randomUUID().toString(), store.generation(provider))
            synchronized(loginStateLock) { pendingWebLogin = pending }
            ProviderWebLoginChallenge(
                provider = provider,
                id = pending.id,
                url = when (mode) {
                    ProviderWebLoginMode.Qr -> "https://music.163.com/#/login"
                    ProviderWebLoginMode.Phone -> "https://y.music.163.com/m/login?redirect_url=https%3A%2F%2Fmusic.163.com%2F&needThirdlogin=false&showQQ=false"
                },
                navigationHosts = WEB_LOGIN_NAVIGATION_HOSTS,
                resourceHosts = WEB_LOGIN_RESOURCE_HOSTS,
                cookieOrigins = WEB_COOKIE_ORIGINS,
                desktopMode = mode == ProviderWebLoginMode.Qr,
            )
        }
    }

    override suspend fun completeWebLogin(
        challengeId: String,
        cookiesByOrigin: Map<String, String>,
    ): ProviderAccountSummary = withContext(Dispatchers.IO) {
        loginOperation("web_identity") {
            loginMutex.withLock {
                val pending = synchronized(loginStateLock) { pendingWebLogin?.takeIf { it.id == challengeId } }
                    ?: loginExpired("web_identity")
                if (store.generation(provider) != pending.initialGeneration) loginExpired("web_identity")
                if (cookiesByOrigin.keys != WEB_COOKIE_ORIGINS.toSet()) loginInvalid("web_identity")
                val cookies = CookieBundle()
                for (origin in listOf(WEB, EAPI)) {
                    val header = cookiesByOrigin.getValue(origin.toString())
                    if (header.length > MAX_COOKIE_BYTES || header.any { it == '\r' || it == '\n' }) loginInvalid("web_identity")
                    val selected = LinkedHashMap<String, Cookie>()
                    for (entry in header.split(';')) {
                        val pair = entry.trim()
                        if (pair.isEmpty()) continue
                        val separator = pair.indexOf('=')
                        if (separator <= 0) loginInvalid("web_identity")
                        val name = pair.substring(0, separator).trim()
                        if (name !in WEB_SESSION_COOKIE_NAMES) continue
                        val cookie = Cookie.parse(origin, "$pair; Path=/; Secure; HttpOnly") ?: loginInvalid("web_identity")
                        // Exported headers have no scope metadata: retain each origin host-only.
                        if (!cookie.hostOnly || cookie.domain != origin.host || cookie.path != "/") loginInvalid("web_identity")
                        val first = selected[name]
                        if (first != null) {
                            // Web CSRF reads the first matching name in the original header order.
                            // Other conflicting session values cannot be silently discarded.
                            if (name != "__csrf" && first.value != cookie.value) loginInvalid("web_identity")
                            continue
                        }
                        selected[name] = cookie
                    }
                    cookies.merge(selected.values.map { StoredCookie(origin, it) })
                }
                requireAuthenticationCookie(cookies)
                val identity = validateIdentity(cookies)
                requireAuthenticationCookie(cookies)
                val context = currentCoroutineContext()
                synchronized(loginStateLock) {
                    context.ensureActive()
                    if (pendingWebLogin !== pending || store.generation(provider) != pending.initialGeneration) {
                        loginExpired("web_identity")
                    }
                    store.saveIfGeneration(loginSession(identity, cookies), pending.initialGeneration).also { pendingWebLogin = null }
                }
            }
        }
    }

    override suspend fun cancelWebLogin(challengeId: String) {
        synchronized(loginStateLock) {
            if (pendingWebLogin?.id == challengeId) pendingWebLogin = null
        }
    }

    private fun loginSession(identity: Identity, cookies: CookieBundle): ProviderAccountSession {
        return ProviderAccountSession(
            provider = provider,
            accountId = identity.id,
            displayName = identity.name,
            credentials = mapOf(COOKIE_KEY to cookies.encode()),
            membership = MembershipState.Unknown,
        )
    }

    private suspend fun <T> loginOperation(step: String, block: suspend () -> T): T = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: ProviderLoginException) {
        // Preserve a more precise identity-stage failure when nesting login operations.
        throw if (error.step != "request") error else ProviderLoginException(
            provider, step, error.failure, error.httpStatus, error.businessCode,
        )
    } catch (_: Exception) {
        throw ProviderLoginException(provider, step, ProviderLoginFailure.Protocol)
    }

    private fun loginExpired(step: String): Nothing = throw ProviderLoginException(provider, step, ProviderLoginFailure.Expired)
    private fun loginInvalid(step: String): Nothing = throw ProviderLoginException(provider, step, ProviderLoginFailure.InvalidInput)

    override suspend fun refreshMembership(accountId: String): ProviderAccountSummary = withContext(Dispatchers.IO) {
        val account = storedAccount(validId(accountId))
        val membership = mobileMembership(account)
        currentCoroutineContext().ensureActive()
        store.updateMembership(account.session, membership.state, membership.expiresAtMs)
    }

    private fun membershipInfo(response: JsonObject, accountId: String): Membership {
        val data = response.objectField("data")
        if (validId(data.text("userId")) != accountId) protocolError()
        // A missing/null package has no rights. A present package requires its own code
        // and unexpired timestamp; renewal flags and unrelated subscriptions do not qualify.
        fun expiry(name: String, vararg codes: Int): Long {
            val value = when (val entry = data[name]) {
                null, JsonNull -> return 0L
                is JsonObject -> entry
                else -> protocolError()
            }
            val code = when (val entry = value["vipCode"]) {
                null, JsonNull -> 0
                is JsonPrimitive -> entry.intOrNull ?: protocolError()
                else -> protocolError()
            }
            val expires = when (val entry = value["expireTime"]) {
                null, JsonNull -> 0L
                is JsonPrimitive -> entry.longOrNull ?: protocolError()
                else -> protocolError()
            }
            return if (code in codes) expires else 0L
        }
        val latestExpiry = maxOf(
            expiry("associator", 100),
            expiry("musicPackage", 210, 220, 230),
            expiry("redplus", 300),
        )
        val state = if (latestExpiry > System.currentTimeMillis()) MembershipState.Active else MembershipState.Inactive
        return Membership(state, latestExpiry.takeIf { it > 0 })
    }

    override suspend fun recommendations(): ProviderRecommendations = withContext(Dispatchers.IO) {
        val account = authenticatedAccount()
        supervisorScope {
            val songsRequest = async {
                try {
                    providerRequest(chain = 3, source = 3) {
                        accountRequest(account, "/api/v3/discovery/recommend/songs", JsonObject(emptyMap()), Mode.Weapi)
                            .objectField("data").arrayField("dailySongs").map { it.objectValue().track(account.session.accountId) }
                    }
                } catch (cancelled: CancellationException) { throw cancelled
                } catch (error: Exception) {
                    if (error is OnlineLibraryException && error.reason == OnlineLibraryFailureReason.Storage) throw error
                    emptyList()
                }
            }
            val playlists = try {
                providerRequest(chain = 3, source = 3) {
                    accountRequest(account, "/api/v1/discovery/recommend/resource", JsonObject(emptyMap()), Mode.Weapi)
                        .arrayField("recommend").map { entry ->
                            val item = entry.objectValue()
                            PersonalizedPlaylist(
                                provider = provider,
                                id = validId(item.text("id")),
                                title = item.requiredName("name"),
                                artworkUrl = artwork(item.optionalText("picUrl")),
                                trackCount = item.nonnegativeLong("trackCount"),
                                creator = when (val creator = item["creator"]) {
                                    null, JsonNull -> ""
                                    is JsonObject -> creator.optionalText("nickname").orEmpty()
                                    else -> protocolError()
                                },
                            )
                        }
                }
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (error: Exception) {
                if (error is OnlineLibraryException && error.reason == OnlineLibraryFailureReason.Storage) throw error
                emptyList()
            }
            val songs = songsRequest.await()
            ensureCurrent(account.session)
            ProviderRecommendations(songs, playlists)
        }
    }

    override suspend fun playlistTracks(id: String, accountId: String): List<Track> = withContext(Dispatchers.IO) {
        val playlistId = validId(id)
        val account = authenticatedAccount(validId(accountId))
        val playlist = accountRequest(
            account,
            "/api/v6/playlist/detail",
            buildJsonObject { put("id", playlistId); put("n", 100000); put("s", 8) },
            Mode.Eapi,
        ).objectField("playlist")
        if (playlist.text("id") != playlistId) protocolError()
        val ids = playlist.arrayField("trackIds").map { validId(it.objectValue().text("id")) }
        if (ids.size > MAX_PLAYLIST_TRACKS || playlist.nonnegativeLong("trackCount") != ids.size.toLong()) {
            throw IOException("NetEase playlist is incomplete or exceeds the supported size")
        }
        val wanted = ids.toHashSet()
        val tracks = LinkedHashMap<String, Track>()
        playlist.arrayField("tracks").forEach { value ->
            val track = value.objectValue().track(account.session.accountId)
            if (track.id !in wanted) protocolError()
            if (tracks.put(track.id, track) != null) protocolError()
        }
        // tracks[] can be truncated even when trackIds[] is complete. Hydrate all missing IDs,
        // obey the documented <=1000 song-detail limit, then restore playlist order/occurrences.
        val missing = wanted.filterNot { it in tracks }
        for (batch in missing.chunked(1000)) {
            val response = accountRequest(
                account,
                "/api/v3/song/detail",
                buildJsonObject {
                    put("c", JsonArray(batch.map { songId -> buildJsonObject { put("id", songId.toLong()) } }).toString())
                },
                Mode.Weapi,
            )
            val requested = batch.toHashSet()
            for (value in response.arrayField("songs")) {
                val track = value.objectValue().track(account.session.accountId)
                if (track.id !in requested || tracks.put(track.id, track) != null) protocolError()
            }
            if (batch.any { it !in tracks }) throw IOException("NetEase playlist contains unavailable song details")
        }
        ensureCurrent(account.session)
        ids.map { tracks.getValue(it) }
    }

    override suspend fun resolveAudio(track: Track, quality: String, accountId: String): ProviderAudioAddress =
        withContext(Dispatchers.IO) {
            var stage = ProviderAudioStage.Account
            try {
                require(track.source == Source.Netease) { "Not a NetEase track" }
                if (track.providerAccountId != null && track.providerAccountId != accountId) {
                    throw ProviderAudioException(provider, stage, ProviderAudioFailure.AccountChanged)
                }
                val id = validId(track.id)
                require(quality in AUDIO_QUALITIES) { "Unsupported NetEase direct audio quality" }
                PlaybackDebugDiagnostics.audio(provider.storageKey, id, quality, stage.name, "resolve-start")
                val account = storedAccount(validId(accountId))
                stage = ProviderAudioStage.Membership
                val checked = account.session
                if (checked.membership == MembershipState.Unknown || checked.membershipCheckedAtMs <= 0 ||
                    checked.membership == MembershipState.Active &&
                    checked.membershipExpiresAtMs?.let { it > System.currentTimeMillis() } != true) {
                    val membership = mobileMembership(account)
                    currentCoroutineContext().ensureActive()
                    store.updateMembership(checked, membership.state, membership.expiresAtMs)
                }
                val currentMembership = store.session(provider)
                    ?: throw ProviderAudioException(provider, stage, ProviderAudioFailure.AccountChanged)
                if (currentMembership.sessionId != account.session.sessionId) {
                    throw ProviderAudioException(provider, stage, ProviderAudioFailure.AccountChanged)
                }
                requireActiveMembership(currentMembership)
                stage = ProviderAudioStage.Resolve
                val data = accountRequest(
                    account,
                    AUDIO_PATH,
                    buildJsonObject {
                        put("ids", JsonArray(listOf(JsonPrimitive(id.toLong()))).toString())
                        put("level", quality)
                        put("encodeType", "aac")
                        put("trialMode", "1")
                        put("faql", "0")
                        put("supportDolby", "false")
                    },
                    Mode.Eapi,
                ).arrayField("data")
                stage = ProviderAudioStage.Validate
                if (data.size != 1) protocolError()
                val audio = data.single().objectValue()
                if (audio.text("id") != id) protocolError()
                audio.successful()
                if (audio["freeTrialInfo"] != null && audio["freeTrialInfo"] != JsonNull) {
                    throw ProviderAudioException(provider, stage, ProviderAudioFailure.Preview)
                }
                val size = audio.nonnegativeLong("size")
                if (size == 0L) throw ProviderAudioException(provider, stage, ProviderAudioFailure.Unavailable)
                // Album/single purchases are separate from subscription membership.
                val fee = audio.optionalNonnegativeLong("fee")
                val paid = audio.optionalNonnegativeLong("payed")
                if ((fee and 4L) != 0L && paid == 0L) {
                    throw ProviderAudioException(provider, stage, ProviderAudioFailure.Purchase)
                }
                val url = audio.optionalText("url")?.takeIf { it.isNotBlank() }
                    ?: throw ProviderAudioException(provider, stage, ProviderAudioFailure.Unavailable)
                val address = try {
                    validatedCdnUrl(url, upgradeHttp = true)
                } catch (_: IOException) {
                    throw ProviderAudioException(provider, stage, ProviderAudioFailure.Origin)
                }
                val actualQuality = audio.requiredName("level")
                if (actualQuality !in AUDIO_QUALITIES) {
                    throw ProviderAudioException(provider, stage, ProviderAudioFailure.Quality)
                }
                val format = audio.requiredName("type").lowercase(java.util.Locale.ROOT)
                val bitrate = (audio["br"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: protocolError()
                // The server selects the available quality and reports the encoded bitrate.
                // AAC and variable-bitrate files need not equal a nominal MP3 bitrate.
                when (format) {
                    "flac" -> if (actualQuality != "lossless" && actualQuality != "hires") protocolError()
                    "mp3", "aac", "m4a" -> if (actualQuality == "lossless" || actualQuality == "hires") protocolError()
                    else -> throw ProviderAudioException(provider, stage, ProviderAudioFailure.Format)
                }
                val current = store.session(provider) ?: throw ProviderAudioException(provider, stage, ProviderAudioFailure.AccountChanged)
                if (current.sessionId != account.session.sessionId) {
                    throw ProviderAudioException(provider, stage, ProviderAudioFailure.AccountChanged)
                }
                requireActiveMembership(current)
                PlaybackDebugDiagnostics.audio(
                    provider.storageKey, id, actualQuality, "resolve", "success", host = address.toHttpUrl().host,
                    expectedBytes = size, format = format, bitrate = bitrate,
                )
                ProviderAudioAddress(address, actualQuality, size)
            } catch (error: CancellationException) {
                throw error
            } catch (error: ProviderAudioException) {
                PlaybackDebugDiagnostics.audio(
                    provider.storageKey, track.id, quality, error.stage.name, "failure-${error.failure.name}",
                    httpStatus = error.httpStatus, businessCode = error.businessCode,
                )
                throw error
            } catch (error: ProviderLoginException) {
                PlaybackDebugDiagnostics.audio(
                    provider.storageKey, track.id, quality, stage.name, "failure-${error.failure.name}",
                    httpStatus = error.httpStatus, businessCode = error.businessCode,
                )
                throw error.asAudioFailure(stage)
            } catch (_: Exception) {
                PlaybackDebugDiagnostics.audio(provider.storageKey, track.id, quality, stage.name, "failure-protocol")
                throw ProviderAudioException(provider, stage, ProviderAudioFailure.Protocol)
            }
        }

    private fun requireActiveMembership(session: ProviderAccountSession) {
        if (session.membership != MembershipState.Active ||
            session.membershipExpiresAtMs?.let { it > System.currentTimeMillis() } != true) {
            throw ProviderAudioException(provider, ProviderAudioStage.Membership, ProviderAudioFailure.Membership)
        }
    }

    private fun storedAccount(expectedId: String? = null): Account {
        val generation = store.generation(provider)
        val session = store.session(provider) ?: throw IOException("NetEase login is required")
        if (session.provider != provider || validId(session.accountId) != (expectedId ?: session.accountId)) {
            throw IOException("NetEase account does not match this request")
        }
        val encoded = session.credentials[COOKIE_KEY] ?: throw IOException("NetEase credentials are missing")
        val cookies = decodeCookies(encoded)
        requireAuthenticationCookie(cookies)
        return Account(session, generation).also(::ensureAccount)
    }

    private suspend fun mobileMembership(account: Account): Membership {
        // With no userId override the endpoint describes the authenticated account.
        // Validate that identity before treating absent packages as known non-membership.
        val response = accountRequest(account, VIP_PATH, JsonObject(emptyMap()), Mode.Eapi)
        return membershipInfo(response, account.session.accountId)
    }

    private suspend fun authenticatedAccount(expectedId: String? = null): Account {
        val account = storedAccount(expectedId)
        val identity = identity(accountRequest(account, "/api/w/nuser/account/get", JsonObject(emptyMap()), Mode.Weapi))
        if (identity.id != account.session.accountId) throw IOException("NetEase session belongs to another account")
        ensureCurrent(account.session)
        return account
    }

    private suspend fun validateIdentity(cookies: CookieBundle): Identity =
        identity(request("/api/w/nuser/account/get", JsonObject(emptyMap()), cookies, Mode.Weapi).successful())

    private fun identity(response: JsonObject): Identity {
        val accountId = validId(response.objectField("account").text("id"))
        val profile = response.objectField("profile")
        if (validId(profile.text("userId")) != accountId) protocolError()
        // Neither profile.vipType nor per-song fee/freeTrial fields establish account membership.
        return Identity(accountId, profile.optionalText("nickname")?.takeIf { it.isNotBlank() } ?: accountId)
    }

    private fun ensureCurrent(session: ProviderAccountSession) {
        if (store.session(provider)?.sessionId != session.sessionId) {
            throw IOException("NetEase account changed; discard this response")
        }
    }

    private fun ensureAccount(account: Account) {
        ensureCurrent(account.session)
        if (store.generation(provider) != account.generation) throw IOException("NetEase account generation changed")
    }

    private suspend fun accountRequest(
        account: Account, path: String, data: JsonObject, mode: Mode, managementWrite: Boolean = false,
    ): JsonObject {
        currentCoroutineContext().ensureActive()
        ensureAccount(account)
        return try {
            val current = store.session(provider) ?: throw IOException("NetEase login is required")
            ensureAccount(account)
            val cookies = decodeCookies(current.credentials[COOKIE_KEY] ?: protocolError())
            requireAuthenticationCookie(cookies)
            request(path, data, cookies, mode, account, managementWrite).also { ensureAccount(account) }.successful()
        } finally {
            ensureAccount(account)
        }
    }

    private fun mergeResponseCookies(cookies: CookieBundle, incoming: List<StoredCookie>, account: Account?) {
        if (incoming.isEmpty()) return
        if (account == null) {
            // Initial identity validation is not bound to a saved session yet.
            cookies.merge(incoming)
            return
        }
        ensureAccount(account)
        try {
            store.updateCredentials(account.session, account.generation) { credentials ->
                val latest = decodeCookies(credentials[COOKIE_KEY] ?: protocolError())
                latest.merge(incoming)
                credentials + (COOKIE_KEY to latest.encode())
            }
        } catch (error: Exception) {
            ensureAccount(account)
            throw OnlineLibraryException(OnlineLibraryStage.Storage, OnlineLibraryFailureReason.Storage)
        }
    }

    private fun requireAuthenticationCookie(cookies: CookieBundle) {
        val webToken = cookies.authenticationToken(WEB)
        val apiToken = cookies.authenticationToken(EAPI)
        if (webToken.isNullOrBlank() || apiToken.isNullOrBlank() || webToken != apiToken) {
            throw ProviderLoginException(provider, "request", ProviderLoginFailure.Rejected)
        }
    }

    private fun JsonObject.track(accountId: String? = null): Track {
        val songId = validId(text("id"))
        val album = objectField("al")
        val artists = arrayField("ar").map { it.objectValue() }
        return Track(
            id = songId,
            source = Source.Netease,
            title = requiredName("name"),
            artist = artists.joinToString(" / ") { it.requiredName("name") },
            album = album.optionalText("name").orEmpty(),
            artworkTemplate = artwork(album.optionalText("picUrl")),
            durationMs = nonnegativeLong("dt"),
            providerAccountId = accountId,
            artistId = artists.firstOrNull()?.optionalId("id").orEmpty(),
            albumId = album.optionalId("id").orEmpty(),
            albumArtist = album.neteaseAlbumArtist().take(300),
            discNumber = neteaseDiscNumber(), trackNumber = positiveIndex("no"),
        )
    }

    internal fun catalogArtwork(value: String): String = if (value.isBlank()) "" else try {
        validatedCdnUrl(value, upgradeHttp = true)
    } catch (_: IOException) {
        ""
    }

    private fun artwork(value: String?): String? {
        if (value.isNullOrBlank()) return null
        // Metadata images use the same restricted CDN origins as playback.
        val parsed = value.toHttpUrlOrNull() ?: protocolError()
        if (parsed.scheme != "http" && parsed.scheme != "https") protocolError()
        return validatedCdnUrl(parsed.newBuilder().scheme("https").build().toString())
    }

    private fun validatedCdnUrl(value: String, upgradeHttp: Boolean = false): String {
        val url = value.toHttpUrlOrNull() ?: throw IOException("Invalid NetEase CDN address")
        val host = url.host
        val approved = host == "music.126.net" || host.endsWith(".music.126.net") ||
            host == "music.163.com" || host.endsWith(".music.163.com")
        val upgrade = upgradeHttp && url.scheme == "http" && url.port == 80
        if ((!url.isHttps || url.port != 443) && !upgrade || !approved ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) {
            throw IOException("Invalid NetEase CDN origin")
        }
        // Keep the approved host, encoded path and signed query intact when upgrading
        // the scheme; never send signed audio over cleartext.
        return if (upgrade) url.newBuilder().scheme("https").build().toString() else url.toString()
    }

    private fun aesEcb(mode: Int, key: ByteArray, input: ByteArray): ByteArray = Cipher.getInstance("AES/ECB/PKCS5Padding").run {
        init(mode, SecretKeySpec(key, "AES"))
        doFinal(input)
    }


    private fun parseObject(bytes: ByteArray): JsonObject = try {
        json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject ?: protocolError()
    } catch (_: SerializationException) {
        protocolError()
    }

    private fun responseObject(bytes: ByteArray, encrypted: Boolean): JsonObject {
        if (!encrypted) return parseObject(bytes)
        val decoded = try {
            aesEcb(Cipher.DECRYPT_MODE, EAPI_KEY.toByteArray(Charsets.UTF_8), bytes)
        } catch (_: GeneralSecurityException) {
            throw IOException("NetEase encrypted response is invalid")
        }
        if (decoded.size >= 2 && decoded[0] == 0x1f.toByte() && decoded[1] == 0x8b.toByte()) {
            val inflated = GZIPInputStream(ByteArrayInputStream(decoded)).source().buffer().use { source ->
                source.request(MAX_RESPONSE_BYTES + 1)
                if (source.buffer.size > MAX_RESPONSE_BYTES) throw IOException("NetEase response exceeds size limit")
                source.readByteArray()
            }
            return parseObject(inflated)
        }
        return parseObject(decoded)
    }

    private suspend fun request(
        path: String, input: JsonObject, cookies: CookieBundle, mode: Mode, account: Account? = null,
        managementWrite: Boolean = false,
    ): JsonObject {
        // Dynamic detail routes accept only numeric provider IDs.
        require(path in API_PATHS || (DETAIL_PATH_PATTERN.matches(path) || CATALOG_ALBUM_PATH.matches(path)) &&
            path.substringAfterLast('/').toLongOrNull() != null) {
            "Unsupported NetEase account endpoint"
        }
        val origin = if (mode == Mode.Weapi) WEB else EAPI
        val url = origin.newBuilder().encodedPath(path.replaceFirst("/api/", "/${mode.path}/")).build()
        val data = input.toMutableMap().apply { put("e_r", JsonPrimitive(mode == Mode.Eapi)) }
        val form = FormBody.Builder()
        var cookieHeader = cookies.header(url)
        if (mode == Mode.Weapi) {
            data["csrf_token"] = JsonPrimitive(cookies.value("__csrf", url).orEmpty())
            val secret = CharArray(16) { BASE62[random.nextInt(BASE62.length)] }.concatToString()
            val encrypted = aesCbc(JsonObject(data).toString(), WEAPI_KEY)
            form.add("params", aesCbc(encrypted, secret))
            val reversed = secret.reversed().toByteArray(Charsets.UTF_8)
            val rsa = BigInteger(1, reversed).modPow(RSA_KEY.publicExponent, RSA_KEY.modulus)
            form.add("encSecKey", rsa.toString(16).padStart(256, '0'))
        } else {
            // The mobile SDK's EAPI branch carries identity in cookies and an empty
            // serialized header. No random device IDs or fabricated attestation tickets.
            data["header"] = JsonPrimitive("{}")
            cookieHeader = cookies.header(
                url,
                mapOf(
                    "os" to "android", "osver" to Build.VERSION.RELEASE,
                    "appver" to ANDROID_APP_VERSION, "buildver" to ANDROID_BUILD_VERSION,
                    "versioncode" to ANDROID_VERSION_CODE, "channel" to "netease",
                ),
                excluded = setOf("deviceId", "sDeviceId", "requestId"),
            )
            val text = JsonObject(data).toString()
            val digest = MessageDigest.getInstance("MD5").digest("nobody${path}use${text}md5forencrypt".toByteArray(Charsets.UTF_8)).hex()
            val plain = "$path-36cd479b6b5-$text-36cd479b6b5-$digest"
            val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(EAPI_KEY.toByteArray(Charsets.UTF_8), "AES"))
            form.add("params", cipher.doFinal(plain.toByteArray(Charsets.UTF_8)).hex(uppercase = true))
        }
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", if (mode == Mode.Weapi) WEB_USER_AGENT else EAPI_USER_AGENT)
            .header("Referer", WEB.toString())
            .apply { if (mode == Mode.Weapi) header("Origin", "https://music.163.com") }
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .apply { cookieHeader.takeIf { it.isNotEmpty() }?.let { header("Cookie", it) } }
            .post(form.build())
            .build()
        currentCoroutineContext().ensureActive()
        account?.let(::ensureAccount)
        return awaitResponse(request, encrypted = mode == Mode.Eapi, managementWrite = managementWrite) { incoming ->
            mergeResponseCookies(cookies, incoming, account)
        }
    }

    private suspend fun awaitResponse(
        request: Request, encrypted: Boolean = false, managementWrite: Boolean = false,
        receiveCookies: (List<StoredCookie>) -> Unit,
    ): JsonObject = suspendCancellableCoroutine { continuation ->
        val transport = if (managementWrite) managementWriteClient else client
        val call = io.github.kid141252010.fantastic.NetworkCoordinator.client(transport).newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(
                    if (e is ProviderLoginException) e else ProviderLoginException(provider, "request", ProviderLoginFailure.Network),
                )
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        if (continuation.isActive) {
                            receiveCookies(Cookie.parseAll(request.url, it.headers).map { cookie -> StoredCookie(request.url, cookie) })
                        }
                        if (!it.isSuccessful) {
                            val code = try {
                                val error = json.parseToJsonElement(it.peekBody(4096).string()) as? JsonObject
                                (error?.get("code") as? JsonPrimitive)?.intOrNull
                            } catch (_: Exception) { null }
                            throw ProviderLoginException(
                                provider, "request",
                                if (code != null && code in VERIFICATION_CODES) ProviderLoginFailure.VerificationRequired else ProviderLoginFailure.Http,
                                httpStatus = it.code, businessCode = code,
                            )
                        }
                        val body = it.body ?: throw IOException("NetEase response is empty")
                        val source = body.source()
                        source.request(MAX_RESPONSE_BYTES + 1)
                        if (source.buffer.size > MAX_RESPONSE_BYTES) throw IOException("NetEase response exceeds size limit")
                        val bytes = source.readByteArray()
                        if (bytes.isEmpty()) throw IOException("NetEase response is empty")
                        val parsed = responseObject(bytes, encrypted)
                        parsed
                    }
                    if (continuation.isActive) continuation.resume(result)
                } catch (error: IOException) {
                    // No response bodies, cookies, QR keys or signed addresses in errors/logs.
                    if (continuation.isActive) continuation.resumeWithException(
                        if (error is ProviderLoginException || error is OnlineLibraryException) error
                        else ProviderLoginException(provider, "request", ProviderLoginFailure.Protocol),
                    )
                }
            }
        })
    }


    private fun aesCbc(text: String, key: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key.toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec("0102030405060708".toByteArray(Charsets.UTF_8)),
        )
        return Base64.encodeToString(cipher.doFinal(text.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    private fun decodeCookies(encoded: String): CookieBundle {
        if (encoded.length > MAX_COOKIE_BYTES) throw IOException("Invalid NetEase stored credentials")
        val entries = try {
            json.parseToJsonElement(encoded) as? JsonArray ?: protocolError()
        } catch (_: SerializationException) {
            throw IOException("Invalid NetEase stored credentials")
        }
        if (entries.size > MAX_COOKIES) throw IOException("Invalid NetEase stored credentials")
        return CookieBundle().apply {
            merge(entries.map { entry ->
                val item = entry.objectValue()
                val origin = item.text("origin").toHttpUrlOrNull() ?: protocolError()
                if (origin.scheme != "https" || origin.port != 443 || origin.host !in API_HOSTS ||
                    origin.username.isNotEmpty() || origin.password.isNotEmpty() || origin.fragment != null) protocolError()
                val cookie = item.restoreCookie(origin)
                StoredCookie(origin, cookie)
            })
        }
    }
    private fun JsonObject.restoreCookie(origin: HttpUrl): Cookie {
        val name = text("name")
        val value = text("value")
        val domain = text("domain")
        val path = text("path")
        val expiresAt = nonnegativeLong("expiresAt")
        val builder = Cookie.Builder().name(name).value(value).path(path)
        if (optionalText("hostOnly") == "true") builder.hostOnlyDomain(domain) else builder.domain(domain)
        if (optionalText("secure") == "true") builder.secure()
        if (optionalText("httpOnly") == "true") builder.httpOnly()
        if (optionalText("persistent") == "true") builder.expiresAt(expiresAt)
        return builder.build().takeIf { it.matches(origin) } ?: protocolError()
    }

    private class CookieBundle {
        private val values = LinkedHashMap<Triple<String, String, String>, StoredCookie>()

        fun merge(incoming: List<StoredCookie>) {
            val now = System.currentTimeMillis()
            values.entries.removeAll { it.value.cookie.expiresAt <= now }
            for (entry in incoming) {
                val cookie = entry.cookie
                if (cookie.name !in WEB_SESSION_COOKIE_NAMES || entry.origin.scheme != "https" || entry.origin.port != 443 ||
                    entry.origin.host !in API_HOSTS || !cookie.matches(entry.origin)) continue
                if (cookie.domain != "163.com" && cookie.domain != "music.163.com" && cookie.domain !in API_HOSTS) continue
                val key = Triple(cookie.domain, cookie.path, cookie.name)
                if (cookie.expiresAt <= now) values.remove(key) else values[key] = entry
            }
            if (values.size > MAX_COOKIES) throw IOException("NetEase session has too many cookies")
        }

        private fun applicable(url: HttpUrl): List<Cookie> = values.values.asSequence().map { it.cookie }
            .filter { it.expiresAt > System.currentTimeMillis() && it.matches(url) }
            .sortedByDescending { it.path.length }
            .toList()

        fun value(name: String, url: HttpUrl): String? = applicable(url).firstOrNull { it.name == name }?.value

        fun authenticationToken(url: HttpUrl): String? {
            var token: String? = null
            for (cookie in applicable(url)) {
                if (cookie.name != "MUSIC_U") continue
                if (token != null && token != cookie.value) return null
                token = cookie.value
            }
            return token
        }

        fun header(
            url: HttpUrl,
            overrides: Map<String, String> = emptyMap(),
            excluded: Set<String> = emptySet(),
        ): String = buildString {
            for (cookie in applicable(url)) {
                val name = cookie.name
                if (name in overrides || name in excluded) continue
                if (isNotEmpty()) append("; ")
                append(name).append('=').append(cookie.value)
            }
            for ((name, value) in overrides) {
                if (isNotEmpty()) append("; ")
                append(name).append('=').append(value)
            }
        }

        fun encode(): String {
            val encoded = JsonArray(values.values.filter { it.cookie.expiresAt > System.currentTimeMillis() }.map {
                buildJsonObject {
                    put("origin", it.origin.toString())
                    put("name", it.cookie.name)
                    put("value", it.cookie.value)
                    put("domain", it.cookie.domain)
                    put("path", it.cookie.path)
                    put("expiresAt", it.cookie.expiresAt)
                    put("hostOnly", it.cookie.hostOnly.toString())
                    put("persistent", it.cookie.persistent.toString())
                    put("secure", it.cookie.secure.toString())
                    put("httpOnly", it.cookie.httpOnly.toString())
                }
            }).toString()
            if (encoded.length > MAX_COOKIE_BYTES) throw IOException("NetEase session credentials exceed size limit")
            return encoded
        }
    }

    private data class PendingWebLogin(val id: String, val initialGeneration: Long)
    private data class Account(val session: ProviderAccountSession, val generation: Long)
    private data class Identity(val id: String, val name: String)
    private data class Membership(val state: MembershipState, val expiresAtMs: Long?)
    private data class StoredCookie(val origin: HttpUrl, val cookie: Cookie)
    private enum class Mode(val path: String) { Weapi("weapi"), Eapi("eapi") }

    private fun JsonObject.code(): Int = (this["code"] as? JsonPrimitive)?.intOrNull ?: protocolError()
    private fun JsonObject.successful(): JsonObject = apply { if (code() != 200) businessError(code()) }
    private fun JsonObject.objectField(name: String): JsonObject = this[name] as? JsonObject ?: protocolError()
    private fun JsonObject.arrayField(name: String): JsonArray = this[name] as? JsonArray ?: protocolError()
    private fun JsonElement.objectValue(): JsonObject = this as? JsonObject ?: protocolError()
    private fun JsonObject.text(name: String): String = (this[name] as? JsonPrimitive)?.takeIf { it != JsonNull }?.content ?: protocolError()
    private fun JsonObject.optionalText(name: String): String? = when (val value = this[name]) {
        null, JsonNull -> null
        is JsonPrimitive -> value.takeIf { it.isString }?.content ?: protocolError()
        else -> protocolError()
    }
    private fun JsonObject.requiredName(name: String): String = optionalText(name)?.takeIf { it.isNotBlank() } ?: protocolError()
    private fun JsonObject.nonnegativeLong(name: String): Long =
        (this[name] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 } ?: protocolError()
    private fun JsonObject.optionalNonnegativeLong(name: String): Long = when (this[name]) {
        null, JsonNull -> 0L
        else -> nonnegativeLong(name)
    }
    private fun JsonObject.optionalId(name: String): String? = when (val value = this[name]) {
        null, JsonNull -> null
        is JsonPrimitive -> value.content.takeIf { it != "0" }?.let(::validId)
        else -> protocolError()
    }
    private fun validId(value: String): String = value.takeIf { ID_PATTERN.matches(it) && it.toLongOrNull() != null }
        ?: throw IllegalArgumentException("Invalid NetEase numeric identifier")
    private fun businessError(code: Int): Nothing = throw ProviderLoginException(
        provider, "request",
        if (code in VERIFICATION_CODES) ProviderLoginFailure.VerificationRequired else ProviderLoginFailure.Rejected,
        businessCode = code,
    )
    private fun protocolError(): Nothing = throw IOException("NetEase protocol response is invalid")
    private fun ByteArray.hex(uppercase: Boolean = false): String {
        val alphabet = if (uppercase) "0123456789ABCDEF" else "0123456789abcdef"
        val output = CharArray(size * 2)
        for (index in indices) {
            val value = this[index].toInt() and 0xff
            output[index * 2] = alphabet[value ushr 4]
            output[index * 2 + 1] = alphabet[value and 15]
        }
        return output.concatToString()
    }

    private companion object {
        val WEB = "https://music.163.com/".toHttpUrl()
        val EAPI = "https://interface3.music.163.com/".toHttpUrl()
        val LEGACY_EAPI = "https://interfacepc.music.163.com/".toHttpUrl()
        val API_HOSTS = setOf(WEB.host, EAPI.host, LEGACY_EAPI.host)
        val WEB_COOKIE_ORIGINS = listOf(WEB.toString(), EAPI.toString())
        val WEB_SESSION_COOKIE_NAMES = setOf("MUSIC_U", "__csrf", "NMTID", "MUSIC_A")
        val WEB_LOGIN_NAVIGATION_HOSTS = setOf(
            "y.music.163.com", "music.163.com", "st.music.163.com",
            "dl.reg.163.com", "dl2.reg.163.com", "dl-v6.reg.163.com", "hc.reg.163.com",
            "webzj.reg.163.com", "webzj2.reg.163.com", "passport-sym3.netease.com", "captcha.aq.163.com",
        )
        val WEB_LOGIN_RESOURCE_HOSTS = WEB_LOGIN_NAVIGATION_HOSTS + setOf(
            "s1.music.126.net", "s2.music.126.net", "s3.music.126.net", "s4.music.126.net", "s5.music.126.net", "s6.music.126.net",
            "p1.music.126.net", "p2.music.126.net", "p3.music.126.net", "p4.music.126.net", "p5.music.126.net", "p6.music.126.net",
            "d2.music.126.net", "interface.music.163.com", "interface3.music.163.com",
            "urswebzj.nosdn.127.net", "webzj.netstatic.net", "webzj-v6.netstatic.net",
            "cstaticdun.126.net", "cstaticdun1.126.net", "acstatic-dun.126.net",
            "c.dun.163.com", "c-v6.dun.163.com", "c.dun.163yun.com",
            "ac.dun.163.com", "ac.dun.163yun.com", "ac-v6.dun.163yun.com",
            "fp-upload.dun.163.com", "clientlogusf.music.163.com",
            "da.dun.163.com", "ye.dun.163yun.com", "pr.nss.netease.com",
        )
        val VERIFICATION_CODES = setOf(702, 703, 10004, 8810, 8820, 8821, 8830, 8860, 8870, 8880)
        val ID_PATTERN = Regex("[1-9][0-9]{0,18}")
        const val COOKIE_KEY = "cookieJar"
        const val VIP_PATH = "/api/music-vip-membership/client/vip/info"
        const val AUDIO_PATH = "/api/song/enhance/player/url/v1"
        const val USER_PLAYLIST_PATH = "/api/user/playlist"
        const val FAVORITE_IDS_PATH = "/api/song/like/get"
        const val ARTIST_SUBLIST_PATH = "/api/artist/sublist"
        const val ALBUM_SUBLIST_PATH = "/api/album/sublist"
        const val PLAYLIST_CREATE_PATH = "/api/playlist/create"
        const val PLAYLIST_ADD_PATH = "/api/playlist/manipulate/tracks"
        const val PLAYLIST_DELETE_PATH = "/api/playlist/remove"
        const val PLAYLIST_RENAME_PATH = "/api/playlist/update/name"
        const val PLAYLIST_PRIVACY_PATH = "/api/playlist/update/privacy"
        const val PLAYLIST_SUBSCRIBE_PATH = "/api/playlist/subscribe"
        const val PLAYLIST_UNSUBSCRIBE_PATH = "/api/playlist/unsubscribe"
        const val SONG_LIKE_PATH = "/api/radio/like"
        val DETAIL_PATH_PATTERN = Regex("^/api/v1/(album|artist)/[1-9][0-9]{0,18}$")
        val CATALOG_ALBUM_PATH = Regex("^/api/(v1/album|artist/albums)/[1-9][0-9]{0,18}$")
        const val LIBRARY_PAGE_SIZE = 100
        const val MAX_LIBRARY_PAGES = 1000
        const val MAX_LIBRARY_RESOURCES = 100000
        const val MAX_LIBRARY_OCCURRENCES = 200000
        const val LIBRARY_WRITE_BATCH = 100
        const val MAX_PLAYLIST_NAME = 40
        const val MAX_ONLINE_WRITE_TRACKS = 100
        val AUDIO_QUALITIES = setOf("standard", "higher", "exhigh", "lossless", "hires")
        const val MAX_COOKIES = 128
        const val MAX_COOKIE_BYTES = 128 * 1024
        const val MAX_RESPONSE_BYTES = 16L * 1024 * 1024
        const val MAX_PLAYLIST_TRACKS = 100000
        const val BASE62 = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        const val WEAPI_KEY = "0CoJUm6Qyw8W8jud"
        const val EAPI_KEY = "e82ckenh8dichen8"
        const val WEB_USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        const val ANDROID_APP_VERSION = "9.6.35"
        const val ANDROID_BUILD_VERSION = "261123203144"
        const val ANDROID_VERSION_CODE = "9006035"
        val EAPI_USER_AGENT = "NeteaseMusic/$ANDROID_APP_VERSION.$ANDROID_BUILD_VERSION($ANDROID_VERSION_CODE);" +
            System.getProperty("http.agent").orEmpty().filter { it.code in 32..126 }
        val API_PATHS = setOf(
            "/api/w/nuser/account/get",
            "/api/v3/discovery/recommend/songs", "/api/v1/discovery/recommend/resource",
            "/api/v6/playlist/detail", "/api/v3/song/detail", VIP_PATH, AUDIO_PATH,
            "/api/search/hot", "/api/search/suggest/web", "/api/artist/head/info/get", "/api/v1/artist/songs",
            USER_PLAYLIST_PATH, FAVORITE_IDS_PATH, ARTIST_SUBLIST_PATH, ALBUM_SUBLIST_PATH,
            PLAYLIST_CREATE_PATH, PLAYLIST_ADD_PATH,
            PLAYLIST_DELETE_PATH, PLAYLIST_RENAME_PATH, PLAYLIST_PRIVACY_PATH,
            PLAYLIST_SUBSCRIBE_PATH, PLAYLIST_UNSUBSCRIBE_PATH, SONG_LIKE_PATH,
            "/api/album/sub", "/api/album/unsub", "/api/artist/sub", "/api/artist/unsub",
        )
        val RSA_KEY = KeyFactory.getInstance("RSA").generatePublic(
            X509EncodedKeySpec(Base64.decode(
                "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDgtQn2JZ34ZC28NWYpAUd98iZ37BUrX/aKzmFbt7clFSs6sXqHauqKWqdtLkF2KexO40H1YTX8z2lSgBBOAxLsvaklV8k4cBFK9snQXE9/DDaFt6Rr7iVZMldczhC0JNgTz+SHXT6CBHuX3e9SdB1Ua44oncaTWz7OBGLbCiK45wIDAQAB",
                Base64.DEFAULT,
            )),
        ) as RSAPublicKey
    }
}
