package io.github.kid141252010.fantastic.data

import io.github.kid141252010.fantastic.apple.runtime.AppleLoginState
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeClient
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeAvailability
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import okhttp3.HttpUrl

/** Account-bound Apple library reads and explicit writes; HTTP acceptance alone is not confirmation. */
internal class AppleOnlineLibraryAdapter(
    private val api: AppleCatalogApi,
    private val runtime: AppleRuntimeClient,
) : ProviderOnlineLibraryAdapter {
    override val source: Source = Source.Apple
    override val supportsPlaylistTrackRemoval: Boolean = true
    override val supportsPrivatePlaylistCreation: Boolean = true
    private val json = Json { ignoreUnknownKeys = true }

    override fun currentAccount(): OnlineAccountKey? {
        val state = runtime.state.value
        val account = state.accountKey ?: return null
        if (state.availability != AppleRuntimeAvailability.Ready || state.login != AppleLoginState.SignedIn) return null
        return OnlineAccountKey(source, account, state.loginGeneration, state.storefront.orEmpty(), runtimeEpoch = state.runtimeEpoch)
    }

    private suspend fun <T> bound(account: OnlineAccountKey, block: suspend (AppleDeviceHttp) -> T): T = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        check(currentAccount() == account) { "apple_library_account_changed" }
        val session = runtime.playbackSession()
        check(currentAccount() == account && session.accountKey == account.accountId) { "apple_library_account_changed" }
        val result = block(AppleDeviceHttp(runtime, expectedSession = session))
        currentCoroutineContext().ensureActive()
        runtime.requireCurrent(session)
        check(currentAccount() == account) { "apple_library_account_changed" }
        result
    }

    private suspend fun request(
        http: AppleDeviceHttp,
        account: OnlineAccountKey,
        path: String,
        params: Map<String, String> = emptyMap(),
        body: String? = null,
        post: Boolean = false,
    ): AppleCatalogResponse {
        currentCoroutineContext().ensureActive()
        check(currentAccount() == account) { "apple_library_account_changed" }
        val url = AppleCatalogRequests.requestUrl(path, params)
        val reply = http.request(url, body = body, method = if (post) "POST" else "GET")
        currentCoroutineContext().ensureActive()
        check(currentAccount() == account) { "apple_library_account_changed" }
        if (reply.code !in 200..299) throw OnlineLibraryException(OnlineLibraryStage.Read,
            OnlineLibraryFailureReason.Http, reply.code.toLong())
        if (reply.body.isBlank()) {
            if (!post) throw IOException("apple_library_response_empty")
            return AppleCatalogResponse()
        }
        val root = json.parseToJsonElement(reply.body) as? JsonObject ?: throw IOException("apple_library_response_invalid")
        if ((root["errors"] as? JsonArray)?.isNotEmpty() == true) throw OnlineLibraryException(
            OnlineLibraryStage.Read, OnlineLibraryFailureReason.Business, appleCatalogErrorCode(reply.body).toLong())
        if (!post && root["data"] !is JsonArray) throw IOException("apple_library_response_incomplete")
        return json.decodeFromJsonElement<AppleCatalogResponse>(root)
    }

    private suspend fun pages(
        http: AppleDeviceHttp,
        account: OnlineAccountKey,
        path: String,
        params: Map<String, String> = emptyMap(),
    ): List<AppleCatalogResource> {
        val values = ArrayList<AppleCatalogResource>()
        val seen = HashSet<String>()
        val route = AppleCatalogRequests.requestUrl(path).encodedPath
        var next: String? = path
        while (next != null) {
            val page = next
            val safe = AppleCatalogRequests.requestUrl(page)
            check(safe.encodedPath == route && seen.add(safe.toString())) { "apple_library_page_invalid" }
            val response = request(http, account, page, params)
            values.addAll(response.data)
            if (values.size > 100_000 || seen.size > 5_000) throw IOException("apple_library_size_limit")
            next = response.next?.takeIf(String::isNotBlank)
        }
        return values
    }

    override suspend fun read(policy: OnlineSyncPolicy): OnlineLibraryReadResult = bound(policy.account) { http ->
        val account = policy.account
        val country = api.accountSearchStorefront()
        check(currentAccount() == account) { "apple_library_account_changed" }
        val resources = LinkedHashMap<String, OnlineLibraryResource>()
        val occurrences = ArrayList<OnlinePlaylistOccurrence>()
        // The list response may omit optional rating fields. Never turn a full sync into per-item requests.
        fun add(resource: AppleCatalogResource, libraryMember: Boolean = false): OnlineLibraryResource? {
            val value = resource.toOnlineResource(libraryMember)?.copy(country = country) ?: return null
            val old = resources[value.key]
            val sameAlbum = old != null && old.catalogId == value.catalogId &&
                (value.catalogAlbumId.isBlank() || old.catalogAlbumId.isBlank() || value.catalogAlbumId == old.catalogAlbumId) &&
                (value.albumId.isBlank() || old.albumId.isBlank() || value.albumId == old.albumId)
            val merged = if (old == null) value else value.copy(
                libraryMember = old.libraryMember || value.libraryMember,
                favorite = old.favorite || value.favorite,
                contentRating = value.contentRating ?: old.contentRating.takeIf { old.catalogId == value.catalogId },
                albumId = value.albumId.ifBlank { if (sameAlbum) old.albumId else "" },
                catalogAlbumId = value.catalogAlbumId.ifBlank { if (sameAlbum) old.catalogAlbumId else "" },
                album = value.album.ifBlank { if (sameAlbum) old.album else "" },
                albumArtist = value.albumArtist.ifBlank { if (sameAlbum) old.albumArtist else "" },
                albumContentRating = value.albumContentRating ?: old.albumContentRating.takeIf { sameAlbum },
                discNumber = value.discNumber.takeIf { it > 0 } ?: if (sameAlbum) old.discNumber else 0,
                trackNumber = value.trackNumber.takeIf { it > 0 } ?: if (sameAlbum) old.trackNumber else 0,
            )
            resources[value.key] = merged
            return merged
        }
        val selected = policy.scope.ids.toHashSet()
        // Library relationships use library IDs; do not equate them with catalog IDs or names.
        val kinds = when (policy.scope.type) {
            OnlineSyncScopeType.Playlists -> listOf("playlists")
            OnlineSyncScopeType.Songs -> listOf("songs", "playlists")
            else -> listOf("songs", "albums", "artists", "playlists")
        }
        for (kind in kinds) {
            val includes = when (kind) {
                "songs" -> "catalog,albums,artists"
                "albums" -> "catalog,artists"
                else -> "catalog"
            }
            val libraryItems = pages(http, account, "/v1/me/library/$kind", mapOf("include" to includes, "extend" to "inFavorites"))
            for (resource in libraryItems) {
                if (kind == "playlists" && policy.scope.type == OnlineSyncScopeType.Playlists && resource.id !in selected) continue
                if (kind == "songs" && policy.scope.type == OnlineSyncScopeType.Songs &&
                    resource.id !in selected && resource.catalogId() !in selected) continue
                add(resource, libraryMember = true)
            }
        }
        val playlists = resources.values.filter { it.kind == OnlineResourceKind.Playlist }
        for (playlist in playlists) {
            val tracks = pages(http, account, "/v1/me/library/playlists/${safeId(playlist.remoteId)}/tracks",
                mapOf("include" to "catalog,albums,artists", "extend" to "inFavorites"))
            tracks.forEachIndexed { index, resource ->
                if (policy.scope.type == OnlineSyncScopeType.Songs && resource.id !in selected && resource.catalogId() !in selected) return@forEachIndexed
                val song = add(resource) ?: return@forEachIndexed
                if (song.kind == OnlineResourceKind.Song) occurrences += OnlinePlaylistOccurrence(
                    playlist.remoteId, "${playlist.remoteId}:$index", song.remoteId, index,
                )
            }
        }
        if (policy.scope.type == OnlineSyncScopeType.Albums || policy.scope.type == OnlineSyncScopeType.Favorites) {
            val albums = resources.values.filter { it.kind == OnlineResourceKind.Album &&
                (it.remoteId in selected || it.catalogId in selected || policy.scope.type == OnlineSyncScopeType.Favorites && it.favorite) }
            for (album in albums) {
                val tracks = pages(http, account, "/v1/me/library/albums/${safeId(album.remoteId)}/tracks",
                    mapOf("include" to "catalog,albums,artists", "extend" to "inFavorites"))
                tracks.forEach { add(it, libraryMember = true) }
            }
        }
        OnlineLibraryReadResult(resources.values.toList(), occurrences, complete = true)
    }

    override suspend fun writablePlaylists(account: OnlineAccountKey): List<OnlineLibraryResource> = bound(account) { http ->
        pages(http, account, "/v1/me/library/playlists")
            .mapNotNull { it.takeIf { playlist -> playlist.attributes.booleanValue("canEdit") }?.toOnlineResource(true) }
    }

    override fun validatePlaylistName(name: String) {
        if (name.isBlank() || name.length > 200) {
            throw OnlineLibraryException(OnlineLibraryStage.WritePreflight, OnlineLibraryFailureReason.InvalidInput)
        }
    }

    override suspend fun createPlaylist(account: OnlineAccountKey, name: String, isPrivate: Boolean): OnlineLibraryResource {
        var createdId: String? = null
        try {
            return bound(account) { http ->
                validatePlaylistName(name)
                val response = managementRequest(http, account, "/v1/me/library/playlists", method = "POST", body = buildJsonObject {
                    put("attributes", buildJsonObject { put("name", name.trim()); put("isPublic", !isPrivate) })
                }.toString(), params = if (isPrivate) emptyMap() else mapOf("with" to "shared"))
                val created = response?.data?.singleOrNull()?.takeIf { it.type == "library-playlists" }
                    ?: throw IOException("apple_library_playlist_not_confirmed")
                createdId = created.id
                awaitVisible(account) {
                    inspect(http, account, OnlineResourceKind.Playlist, created.id)?.takeIf {
                        it.resource.title == name.trim() && it.isPrivate == isPrivate
                    }?.resource
                } ?: throw OnlineLibraryException(OnlineLibraryStage.VerifyTracks, OnlineLibraryFailureReason.Incomplete)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (createdId == null) throw error
            val changed = currentAccount() != account
            val failure = error as? OnlineLibraryException
            throw OnlineLibraryException(
                if (changed) OnlineLibraryStage.Account else failure?.stage ?: OnlineLibraryStage.VerifyTracks,
                if (changed) OnlineLibraryFailureReason.AccountChanged else failure?.reason ?: OnlineLibraryFailureReason.Incomplete,
                failure?.numericCode, createdId)
        }
    }

    override suspend fun addTracks(
        account: OnlineAccountKey,
        target: OnlineWriteTarget,
        tracks: List<Track>,
    ): OnlineWriteReceipt = bound(account) { http ->
        require(tracks.isNotEmpty() && tracks.size <= 1000)
        require(tracks.all { it.source == source && validCatalogId(source, "song", it.id) })
        val ids = tracks.map { it.id }.distinct()
        val before = targetMembership(http, account, target, ids)
        // Unknown is not a confirmed negative and must not trigger a write.
        val missing = ids.filter { before[it] == false }
        for (batch in missing.chunked(100)) {
            if (target.kind == OnlineWriteTargetKind.Playlist) {
                request(http, account, "/v1/me/library/playlists/${safeId(target.playlistId)}/tracks", body = buildJsonObject {
                    put("data", JsonArray(batch.map { id -> buildJsonObject { put("id", id); put("type", "songs") } }))
                }.toString(), post = true)
            } else {
                val path = if (target.kind == OnlineWriteTargetKind.Favorites) "/v1/me/favorites" else "/v1/me/library"
                request(http, account, path, mapOf("ids[songs]" to batch.joinToString(",")), post = true)
            }
        }
        val confirmed = ids.filterTo(HashSet()) { before[it] == true }
        if (missing.isNotEmpty()) awaitVisible(account) {
            val pending = missing.filterNot { it in confirmed }
            targetMembership(http, account, target, pending).forEach { (id, present) ->
                if (present == true) confirmed.add(id)
            }
            if (pending.all { it in confirmed }) Unit else null
        }
        OnlineWriteReceipt(ids.filter { it in confirmed }, ids.filterNot { it in confirmed })
    }

    override suspend fun verifyTracks(
        account: OnlineAccountKey,
        target: OnlineWriteTarget,
        tracks: List<Track>,
    ): OnlineWriteReceipt = bound(account) { http ->
        require(tracks.size <= 100_000 && tracks.all {
            it.source == source && validCatalogId(source, "song", it.id) &&
                (it.providerAccountId == null || it.providerAccountId == account.accountId)
        })
        val ids = tracks.map { it.id }.distinct()
        val members = targetMembership(http, account, target, ids)
        OnlineWriteReceipt(ids.filter { members[it] == true }, ids.filterNot { members[it] == true })
    }

    private suspend fun targetMembership(http: AppleDeviceHttp, account: OnlineAccountKey, target: OnlineWriteTarget,
        ids: List<String>): Map<String, Boolean?> {
        if (target.kind == OnlineWriteTargetKind.Favorites) {
            require(target.playlistId.isEmpty())
            return ids.associateWith { id ->
                val state = inspect(http, account, OnlineResourceKind.Song, id)
                state?.takeIf { it.canSetFavorite }?.resource?.favorite
            }
        }
        if (target.kind == OnlineWriteTargetKind.Playlist) {
            val playlist = request(http, account, "/v1/me/library/playlists/${safeId(target.playlistId)}").data.singleOrNull()
            if (playlist?.id != target.playlistId || playlist.type != "library-playlists" || !playlist.attributes.booleanValue("canEdit")) {
                throw OnlineLibraryException(OnlineLibraryStage.ResolveTarget, OnlineLibraryFailureReason.TargetRejected)
            }
        } else require(target.playlistId.isEmpty())
        val path = if (target.kind == OnlineWriteTargetKind.Playlist)
            "/v1/me/library/playlists/${safeId(target.playlistId)}/tracks" else "/v1/me/library/songs"
        val members = pages(http, account, path, mapOf("include" to "catalog", "extend" to "inFavorites"))
            .mapNotNullTo(HashSet()) { it.catalogId() }
        return ids.associateWith { it in members }
    }

    /** Only visibility is retried: rejected reads propagate, and writes stay outside this loop. */
    private suspend fun <T : Any> awaitVisible(account: OnlineAccountKey, read: suspend () -> T?): T? {
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            check(currentAccount() == account) { "apple_library_account_changed" }
            val result = read()
            currentCoroutineContext().ensureActive()
            check(currentAccount() == account) { "apple_library_account_changed" }
            if (result != null || attempt >= 3) return result
            // Same bounded 500/1000/2000 ms backoff as the catalog client, without write retries.
            delay(500L shl attempt++)
        }
    }

    private suspend fun confirmChange(account: OnlineAccountKey, visible: suspend () -> Boolean) {
        awaitVisible(account) { if (visible()) Unit else null }
            ?: throw OnlineLibraryException(OnlineLibraryStage.VerifyTracks, OnlineLibraryFailureReason.Incomplete)
    }

    override suspend fun inspectResource(account: OnlineAccountKey, kind: OnlineResourceKind, id: String): OnlineLibraryManagementState? =
        bound(account) { http -> inspect(http, account, kind, id) }

    override suspend fun mutateResource(account: OnlineAccountKey, kind: OnlineResourceKind, id: String,
        mutation: OnlineLibraryMutation) = bound(account) { http ->
        val before = inspect(http, account, kind, id)
            ?: throw OnlineLibraryException(OnlineLibraryStage.WritePreflight, OnlineLibraryFailureReason.TargetRejected)
        val resource = before.resource
        val entityPath = "/v1/me/library/${kind.appleType()}/${safeId(resource.remoteId)}"
        fun requireCapability(allowed: Boolean) {
            if (!allowed) throw OnlineLibraryException(OnlineLibraryStage.WritePreflight, OnlineLibraryFailureReason.TargetRejected)
        }
        when (mutation.action) {
            OnlineLibraryAction.Delete -> {
                requireCapability(before.canDelete && resource.libraryMember)
                managementRequest(http, account, entityPath, method = "DELETE")
                confirmChange(account) {
                    managementRequest(http, account, entityPath, allowMissing = true)?.data.isNullOrEmpty()
                }
            }
            OnlineLibraryAction.Rename, OnlineLibraryAction.MakePrivate, OnlineLibraryAction.MakePublic -> {
                val rename = mutation.action == OnlineLibraryAction.Rename
                requireCapability(if (rename) before.canRename else before.canSetPrivacy)
                if (rename) validatePlaylistName(mutation.name)
                val public = when (mutation.action) {
                    OnlineLibraryAction.MakePrivate -> false
                    OnlineLibraryAction.MakePublic -> true
                    else -> null
                }
                managementRequest(http, account, entityPath, method = "PATCH", body = buildJsonObject {
                    put("attributes", buildJsonObject {
                        if (rename) put("name", mutation.name.trim()) else put("isPublic", public!!)
                    })
                }.toString(), params = if (public == true) mapOf("with" to "shared", "platform" to "web")
                    else mapOf("platform" to "web"))
                confirmChange(account) {
                    val after = inspect(http, account, kind, resource.remoteId)
                    after != null && (if (rename) after.resource.title == mutation.name.trim() else after.isPrivate == !public!!)
                }
            }
            OnlineLibraryAction.Favorite, OnlineLibraryAction.Unfavorite -> {
                requireCapability(before.canSetFavorite)
                val favorite = mutation.action == OnlineLibraryAction.Favorite
                managementRequest(http, account, "/v1/me/favorites", method = if (favorite) "POST" else "DELETE",
                    params = mapOf("ids[${resource.providerType}]" to safeId(resource.remoteId), "platform" to "web"))
                confirmChange(account) {
                    val after = inspect(http, account, kind, resource.catalogId ?: resource.remoteId)
                    after?.canSetFavorite == true && after.resource.favorite == favorite
                }
            }
            OnlineLibraryAction.AddToLibrary -> {
                requireCapability(before.canAddToLibrary)
                val catalogId = resource.catalogId!!
                managementRequest(http, account, "/v1/me/library", method = "POST",
                    params = mapOf("ids[${kind.appleType()}]" to safeId(catalogId)))
                confirmChange(account) {
                    inspect(http, account, kind, catalogId)?.resource?.libraryMember == true
                }
            }
            OnlineLibraryAction.RemoveTracks -> {
                requireCapability(before.canRemoveTracks)
                require(mutation.tracks.isNotEmpty() && mutation.tracks.size <= 100_000 && mutation.tracks.all {
                    it.source == source && validCatalogId(source, "song", it.id) &&
                        (it.providerAccountId == null || it.providerAccountId == account.accountId)
                })
                val ids = mutation.tracks.mapTo(HashSet()) { it.id }
                val path = "$entityPath/tracks"
                val members = managementTracks(http, account, path)
                val libraryIds = members.filter { it.catalogId() in ids }.map {
                    if (it.type != "library-songs") throw OnlineLibraryException(
                        OnlineLibraryStage.ResolveTracks, OnlineLibraryFailureReason.Incomplete)
                    safeId(it.id)
                }.distinct()
                // The provider's mode=all removes every matching occurrence of these real library IDs.
                for (libraryId in libraryIds) managementRequest(http, account, path, method = "DELETE",
                    params = mapOf("ids[library-songs]" to libraryId, "mode" to "all"))
                val removedIds = libraryIds.toHashSet()
                confirmChange(account) {
                    managementTracks(http, account, path).none { it.id in removedIds || it.catalogId() in ids }
                }
            }
        }
    }

    private suspend fun inspect(http: AppleDeviceHttp, account: OnlineAccountKey, kind: OnlineResourceKind,
        id: String): OnlineLibraryManagementState? {
        safeId(id)
        val type = kind.appleType()
        val country = api.accountSearchStorefront()
        check(currentAccount() == account) { "apple_library_account_changed" }
        val catalogInput = validCatalogId(source, kind.name.lowercase(), id)
        val path = if (catalogInput) "/v1/catalog/$country/$type/$id" else "/v1/me/library/$type/$id"
        var raw = managementRequest(http, account, path, params = if (catalogInput)
            mapOf("relate" to "library", "extend" to "inFavorites", "fields[$type]" to
                "name,artistName,albumName,artwork,durationInMillis,playParams,inLibrary,personalRating")
            else mapOf("include" to "catalog", "extend" to "inFavorites"), allowMissing = true)?.data?.singleOrNull()
            ?: return null
        if (raw.id != id || raw.type != (if (catalogInput) type else "library-$type")) {
            throw OnlineLibraryException(OnlineLibraryStage.Read, OnlineLibraryFailureReason.Malformed)
        }
        val catalogFavorite = raw.favoriteStatus()
        if (catalogInput) {
            val library = raw.relationships["library"]?.data?.singleOrNull()
            if (library != null) {
                if (library.type != "library-$type") throw OnlineLibraryException(
                    OnlineLibraryStage.Read, OnlineLibraryFailureReason.Malformed)
                raw = managementRequest(http, account, "/v1/me/library/$type/${safeId(library.id)}",
                    mapOf("include" to "catalog", "extend" to "inFavorites"), allowMissing = true)?.data?.singleOrNull()
                    ?: return null
                if (raw.id != library.id || raw.type != library.type) throw OnlineLibraryException(
                    OnlineLibraryStage.Read, OnlineLibraryFailureReason.Malformed)
            } else if (raw.attributes.booleanValue("inLibrary")) {
                return null
            }
        }
        val inLibrary = raw.type == "library-$type"
        var favorite = raw.favoriteStatus() ?: catalogFavorite
        if (favorite == null) {
            // The Web client's fresh library-state request explicitly asks for personalRating.
            favorite = managementRequest(http, account, if (inLibrary) "/v1/me/library/$type/${safeId(raw.id)}" else path,
                mapOf("fields[${raw.type}]" to "personalRating", "extend" to "inFavorites"), allowMissing = true)?.data?.singleOrNull()
                ?.takeIf { it.id == raw.id && it.type == raw.type }?.favoriteStatus()
        }
        val value = raw.toOnlineResource(inLibrary)?.copy(country = country, favorite = favorite ?: false) ?: return null
        val playlist = kind == OnlineResourceKind.Playlist && inLibrary
        val editable = playlist && raw.attributes.booleanValue("canEdit")
        val isPrivate = if (playlist) raw.attributes.optionalBoolean("isPublic")?.not() else null
        return OnlineLibraryManagementState(value,
            canDelete = inLibrary && when (kind) {
                OnlineResourceKind.Song, OnlineResourceKind.Album -> true
                OnlineResourceKind.Playlist -> raw.attributes.booleanValue("canDelete")
                OnlineResourceKind.Artist -> false
            },
            canRename = editable,
            canSetPrivacy = editable && isPrivate != null,
            isPrivate = isPrivate,
            canRemoveTracks = editable,
            canSetFavorite = favorite != null,
            canAddToLibrary = !inLibrary && kind != OnlineResourceKind.Artist && value.catalogId != null)
    }

    private suspend fun managementRequest(http: AppleDeviceHttp, account: OnlineAccountKey, path: String,
        params: Map<String, String> = emptyMap(), method: String = "GET", body: String? = null,
        allowMissing: Boolean = false): AppleCatalogResponse? {
        currentCoroutineContext().ensureActive()
        check(currentAccount() == account) { "apple_library_account_changed" }
        val url = HttpUrl.Builder().scheme("https").host("amp-api.music.apple.com").encodedPath(path)
            .apply { params.forEach { (key, value) -> addQueryParameter(key, value) } }.build()
        val reply = http.request(url, body = body, method = method, libraryManagement = true)
        currentCoroutineContext().ensureActive()
        check(currentAccount() == account) { "apple_library_account_changed" }
        if (allowMissing && reply.code == 404) return null
        if (reply.code !in 200..299) throw OnlineLibraryException(OnlineLibraryStage.Read,
            OnlineLibraryFailureReason.Http, reply.code.toLong())
        if (reply.body.isBlank()) {
            if (method == "GET") throw OnlineLibraryException(OnlineLibraryStage.Read, OnlineLibraryFailureReason.Incomplete)
            return AppleCatalogResponse()
        }
        val root = json.parseToJsonElement(reply.body) as? JsonObject
            ?: throw OnlineLibraryException(OnlineLibraryStage.Read, OnlineLibraryFailureReason.Malformed)
        if ((root["errors"] as? JsonArray)?.isNotEmpty() == true) throw OnlineLibraryException(
            OnlineLibraryStage.Read, OnlineLibraryFailureReason.Business, appleCatalogErrorCode(reply.body).toLong())
        if (method == "GET" && root["data"] !is JsonArray) throw OnlineLibraryException(
            OnlineLibraryStage.Read, OnlineLibraryFailureReason.Incomplete)
        return json.decodeFromJsonElement<AppleCatalogResponse>(root)
    }

    private suspend fun managementTracks(http: AppleDeviceHttp, account: OnlineAccountKey, path: String): List<AppleCatalogResource> {
        val result = ArrayList<AppleCatalogResource>()
        val seen = HashSet<String>()
        var offset: String? = null
        do {
            val response = managementRequest(http, account, path, mapOf("include" to "catalog") +
                (offset?.let { mapOf("offset" to it) } ?: emptyMap()))!!
            result.addAll(response.data)
            if (result.size > 100_000 || seen.size > 5_000) throw IOException("apple_library_size_limit")
            offset = response.next?.takeIf(String::isNotBlank)?.let { next ->
                val nextUrl = HttpUrl.Builder().scheme("https").host("amp-api.music.apple.com").build().resolve(next)
                    ?: throw IOException("apple_library_page_invalid")
                if (nextUrl.scheme != "https" || nextUrl.host != "amp-api.music.apple.com" || nextUrl.port != 443 ||
                    nextUrl.encodedPath != path || nextUrl.username.isNotEmpty() || nextUrl.password.isNotEmpty()) {
                    throw IOException("apple_library_page_invalid")
                }
                nextUrl.queryParameter("offset")?.takeIf { it.toLongOrNull()?.let { n -> n >= 0 } == true && seen.add(it) }
                    ?: throw IOException("apple_library_page_invalid")
            }
        } while (offset != null)
        return result
    }

    private fun safeId(id: String): String {
        require(id.isNotEmpty() && id.length <= 256 && id.all { it.isLetterOrDigit() && it.code < 128 || it in ".-_" })
        return id
    }
}

private fun OnlineResourceKind.appleType(): String = when (this) {
    OnlineResourceKind.Song -> "songs"
    OnlineResourceKind.Album -> "albums"
    OnlineResourceKind.Artist -> "artists"
    OnlineResourceKind.Playlist -> "playlists"
}

private fun JsonObject.optionalBoolean(name: String): Boolean? =
    (this[name] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

private fun AppleCatalogResource.favoriteStatus(): Boolean? {
    attributes.optionalBoolean("inFavorites")?.let { return it }
    (attributes["personalRating"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()?.let { return it == 1 }
    return relationships["catalog"]?.data?.firstOrNull()?.favoriteStatus()
}

private fun AppleCatalogResource.catalogId(): String? = when (type) {
    "songs", "albums", "artists", "playlists" -> id
    else -> relationships["catalog"]?.data?.firstOrNull()?.id ?: (attributes["playParams"] as? JsonObject)?.stringValue("catalogId")
}

private fun AppleCatalogResource.toOnlineResource(libraryMember: Boolean): OnlineLibraryResource? {
    val kind = when (type) {
        "songs", "library-songs" -> OnlineResourceKind.Song
        "albums", "library-albums" -> OnlineResourceKind.Album
        "artists", "library-artists" -> OnlineResourceKind.Artist
        "playlists", "library-playlists" -> OnlineResourceKind.Playlist
        "music-videos", "library-music-videos" -> return null
        else -> throw IOException("apple_library_resource_type_invalid")
    }
    val catalog = relationships["catalog"]?.data?.firstOrNull()
    val artists = relationships["artists"]?.data.orEmpty()
    val catalogArtists = catalog?.relationships?.get("artists")?.data.orEmpty()
    val relatedAlbum = relationships["albums"]?.data?.firstOrNull()
    val catalogAlbum = catalog?.relationships?.get("albums")?.data?.firstOrNull { it.type == "albums" }
        ?: relatedAlbum?.takeIf { it.type == "albums" }
        ?: relatedAlbum?.relationships?.get("catalog")?.data?.firstOrNull { it.type == "albums" }
    fun index(key: String) = attributes.positiveIndex(key).takeIf { it > 0 } ?: catalog?.attributes?.positiveIndex(key) ?: 0
    return OnlineLibraryResource(
        kind = kind,
        remoteId = id,
        catalogId = catalogId(),
        title = name.take(300),
        artist = artist.take(300),
        album = album.ifBlank { catalog?.album.orEmpty() }.ifBlank { relatedAlbum?.attributes?.stringValue("name").orEmpty() }
            .ifBlank { catalogAlbum?.attributes?.stringValue("name").orEmpty() }.take(300),
        artwork = artwork?.stringValue("url"),
        durationMs = durationMs,
        artistId = artists.firstOrNull()?.id ?: catalogArtists.firstOrNull()?.id.orEmpty(),
        albumId = relatedAlbum?.id ?: catalogAlbum?.id.orEmpty(),
        albumArtist = (attributes.stringValue("albumArtistName") ?: catalog?.attributes?.stringValue("albumArtistName")
            ?: relatedAlbum?.artist?.takeIf(String::isNotBlank) ?: catalogAlbum?.artist.orEmpty()).take(300),
        discNumber = index("discNumber"), trackNumber = index("trackNumber"),
        contentRating = contentRating ?: catalog?.contentRating,
        albumContentRating = relatedAlbum?.contentRating ?: catalogAlbum?.contentRating,
        favorite = favoriteStatus() ?: false,
        providerType = type,
        observedAtMs = System.currentTimeMillis(),
        libraryMember = libraryMember,
        artistIds = (artists + catalogArtists).map { it.id }.distinct(),
        artistNames = (artists + catalogArtists).map { it.name.take(300) }.distinct(),
        writeId = catalogId(),
        catalogArtistId = catalogArtists.firstOrNull()?.id ?: artists.firstOrNull { it.type == "artists" }?.id.orEmpty(),
        catalogAlbumId = catalogAlbum?.id ?: relatedAlbum?.catalogId().orEmpty(),
    )
}

private fun JsonObject.stringValue(name: String): String? =
    (this[name] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)

private fun JsonObject.booleanValue(name: String): Boolean =
    (this[name] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() ?: false
