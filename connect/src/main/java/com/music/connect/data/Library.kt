package com.music.connect.data

import android.util.Log
import com.music.connect.net.ApiJson
import com.music.connect.net.ApiTrack
import com.music.connect.net.Playlist
import com.music.connect.net.PlaylistPerson
import com.music.connect.net.PlaylistSummary
import com.music.connect.net.ServerApi
import com.music.connect.net.ServerException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64

/**
 * A playlist as the app shows it. [mine] is false for one someone else ([owner]) shared with the
 * person; [members] are the people it's shared with (besides its owner).
 */
data class PlaylistInfo(
    val id: String,
    val name: String,
    val count: Int,
    val artwork: List<String>,
    val keepOffline: Boolean,
    val mine: Boolean = true,
    val owner: PlaylistPerson? = null,
    val members: List<PlaylistPerson> = emptyList(),
) {
    /** Someone else's, or shared with others: everyone adds, removes and reorders its songs. */
    val shared: Boolean get() = !mine || members.isNotEmpty()
}

/** A song in a playlist; [addedBy] is who put it there, on a shared playlist. */
data class Entry(val entryId: String, val track: ApiTrack, val addedBy: PlaylistPerson? = null)

/**
 * The person's playlists, kept on the phone so they're there offline (and on satellite, without
 * waiting for the server). Changes apply here at once and are queued for the server; [sync]
 * sends them, in order, then brings the phone's copies up to date. A change the server refuses
 * (the playlist was deleted elsewhere, say) is dropped rather than retried forever.
 *
 * Playlists others shared with the person arrive the same way, and their songs are added,
 * removed and reordered just like the person's own; only the owner renames, deletes or shares
 * one, and the others can [leave] it.
 */
class Library(
    private val db: ConnectDb,
    private val api: ServerApi,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Called after a change, to send it when there's a connection. */
    private val onChanged: () -> Unit = {},
    /** The person signed in, as songs they add say (null when not known). */
    private val me: () -> PlaylistPerson? = { null },
) {
    private val playlists = db.playlists()
    private val pending = db.pending()
    private val syncLock = Mutex()

    /** Every playlist, the last played or changed first. */
    val all: Flow<List<PlaylistInfo>> = combine(playlists.all(), playlists.counts()) { rows, counts ->
        val byId = counts.associate { it.playlistId to it.count }
        rows.map { it.info(byId[it.id] ?: 0) }
    }

    fun playlist(id: String): Flow<PlaylistInfo?> = combine(playlists.one(id), playlists.entries(id)) { row, entries -> row?.info(entries.size) }

    fun entries(id: String): Flow<List<Entry>> = playlists.entries(id).map { rows -> rows.mapNotNull { it.toEntry() } }

    suspend fun entriesNow(id: String): List<Entry> = playlists.entriesNow(id).mapNotNull { it.toEntry() }

    val pendingCount: Flow<Int> = pending.count()

    suspend fun create(name: String, tracks: List<ApiTrack> = emptyList()): String {
        val id = newId()
        val now = clock()
        playlists.replace(PlaylistRow(id, name.trim().ifBlank { "New playlist" }, 0, now, sharing = encodeSharing(Sharing())), tracks.mapIndexed { i, t -> entryRow(id, "local-${newId()}", i, t, now) })
        queue(KIND_CREATE, id, ApiJson.encodeToString(CreatePayload.serializer(), CreatePayload(name, tracks)))
        return id
    }

    suspend fun add(id: String, tracks: List<ApiTrack>) {
        val songs = tracks.filter { it.isSong || it.isStationTrack }.map(::asSong)
        if (songs.isEmpty()) return
        val start = playlists.count(id)
        val localIds = songs.map { "local-${newId()}" }
        // On a shared playlist each song says who added it: here, the person themself.
        val by = me()?.takeIf { playlists.get(id)?.sharing()?.shared == true }
        playlists.insertEntries(songs.mapIndexed { i, t -> entryRow(id, localIds[i], start + i, t, clock(), by) })
        changed(id)
        queue(KIND_ADD, id, ApiJson.encodeToString(AddPayload.serializer(), AddPayload(songs, localIds)))
    }

    /** It moves up the list at once, before the server has heard. */
    private suspend fun changed(id: String) {
        playlists.get(id)?.let { playlists.upsert(it.copy(updatedAt = clock())) }
    }

    /** Notes that a playlist started playing: it goes to the top of the list, here and on the person's other devices. */
    suspend fun played(id: String) {
        playlists.get(id)?.let { playlists.upsert(it.copy(playedAt = clock())) }
        runCatching { api.playlistPlayed(id) }
    }

    suspend fun remove(id: String, entryIds: List<String>) {
        playlists.deleteEntries(id, entryIds)
        changed(id)
        val (local, server) = entryIds.partition { it.startsWith("local-") }
        // Songs added here and not sent yet just leave the waiting change.
        if (local.isNotEmpty()) {
            pending.all().filter { it.playlistId == id && it.kind == KIND_ADD }.forEach { row ->
                val add = ApiJson.decodeFromString(AddPayload.serializer(), row.payload)
                val keep = add.localIds.indices.filter { add.localIds[it] !in local }
                if (keep.size == add.localIds.size) return@forEach
                if (keep.isEmpty()) pending.delete(row.id)
                else pending.update(row.copy(payload = ApiJson.encodeToString(AddPayload.serializer(), AddPayload(keep.map { add.tracks[it] }, keep.map { add.localIds[it] }))))
            }
        }
        if (server.isNotEmpty()) queue(KIND_REMOVE, id, ApiJson.encodeToString(ListSerializer(String.serializer()), server))
    }

    /** Renames one of the person's own playlists (only its owner can). */
    suspend fun rename(id: String, name: String) {
        val row = playlists.get(id) ?: return
        if (row.sharing()?.mine == false) return
        playlists.upsert(row.copy(name = name.trim(), updatedAt = clock()))
        queue(KIND_RENAME, id, ApiJson.encodeToString(String.serializer(), name.trim()))
    }

    /** Deletes one of the person's own playlists, everywhere; someone else's is left instead. */
    suspend fun delete(id: String) {
        if (playlists.get(id)?.sharing()?.mine == false) return leave(id)
        playlists.delete(id)
        playlists.clearEntries(id)
        queue(KIND_DELETE, id, "\"\"")
    }

    /**
     * Leaves a playlist someone else shared with the person: it goes from their playlists (here
     * at once, and on the server when there's a connection). The songs they added stay in it.
     */
    suspend fun leave(id: String) {
        playlists.delete(id)
        playlists.clearEntries(id)
        queue(KIND_LEAVE, id, ApiJson.encodeToString(String.serializer(), me()?.id.orEmpty()))
    }

    /** Everyone else on the server, to share with. Needs a connection. */
    suspend fun people(): List<PlaylistPerson> = api.people()

    /** Shares one of the person's playlists with [person]. Needs a connection. */
    suspend fun share(id: String, person: PlaylistPerson) {
        // A playlist made here and not sent yet has to reach the server first.
        if (pending.all().isNotEmpty()) sync()
        val summary = api.sharePlaylist(id, person.id)
        setSharing(id, summary.sharing())
    }

    /** Stops sharing one of the person's playlists with [person]. Needs a connection. */
    suspend fun stopSharing(id: String, person: PlaylistPerson) {
        api.unsharePlaylist(id, person.id)
        playlists.get(id)?.sharing()?.let { setSharing(id, it.copy(members = it.members.filter { m -> m.id != person.id })) }
    }

    /** Keeps who a playlist is shared with; the next sync brings who added each song. */
    private suspend fun setSharing(id: String, sharing: Sharing) {
        val row = playlists.get(id) ?: return
        playlists.upsert(row.copy(sharing = encodeSharing(sharing)))
        onChanged()
    }

    /** Reordering needs the server (another device may have changed the playlist meanwhile). */
    suspend fun reorder(id: String, order: List<String>) {
        sync()
        val row = playlists.get(id) ?: return
        if (order.any { it.startsWith("local-") }) throw ServerException(0, "Wait for the playlist to finish syncing first")
        store(api.reorderPlaylist(id, row.revision, order))
    }

    suspend fun setKeepOffline(id: String, keep: Boolean) {
        val row = playlists.get(id) ?: return
        playlists.upsert(row.copy(keepOffline = keep))
    }

    suspend fun offlinePlaylists(): List<String> = playlists.allNow().filter { it.keepOffline }.map { it.id }

    /** Sends waiting changes, then brings every playlist up to date. Throws if offline. */
    suspend fun sync() = syncLock.withLock {
        for (row in pending.all()) {
            try {
                apply(row)
            } catch (e: ServerException) {
                // The server understood and said no (404 for a playlist deleted elsewhere…): drop it.
                if (e.code in 400..499 && e.code != 401 && e.code != 408 && e.code != 429) {
                    Log.w(TAG, "Dropping a change the server refused: ${row.kind} ${e.message}")
                } else {
                    throw e
                }
            }
            pending.delete(row.id)
        }
        val remote = api.playlists()
        val local = playlists.allNow().associateBy { it.id }
        for (summary in remote) {
            val mine = local[summary.id]
            // A playlist kept before the app knew about sharing (no sharing yet) is fetched again too.
            if (mine == null || mine.revision != summary.revision || playlists.count(summary.id) != summary.count || mine.sharing == null) {
                try {
                    store(api.playlist(summary.id), keepOffline = mine?.keepOffline ?: false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Offline or signed out: try again later. Anything else is this playlist's
                    // alone, and mustn't keep the others from arriving.
                    if (isOffline(e) || (e is ServerException && e.code == 401)) throw e
                    Log.w(TAG, "Couldn't bring playlist ${summary.id} up to date: ${e.message}")
                }
            } else if (mine.updatedAt != summary.updatedAt || mine.playedAt < (summary.playedAt ?: 0)) {
                // Its songs are the same, but it's been played (or touched) on another device.
                playlists.get(summary.id)?.let { playlists.upsert(it.copy(updatedAt = summary.updatedAt, playedAt = maxOf(it.playedAt, summary.playedAt ?: 0))) }
            }
        }
        val remoteIds = remote.map { it.id }.toSet()
        // Deleted elsewhere (nothing here is waiting to create it: the queue is empty now).
        local.keys.filter { it !in remoteIds }.forEach { playlists.delete(it); playlists.clearEntries(it) }
    }

    private suspend fun apply(row: PendingRow) {
        when (row.kind) {
            KIND_CREATE -> {
                val create = ApiJson.decodeFromString(CreatePayload.serializer(), row.payload)
                try {
                    api.createPlaylist(row.playlistId, create.name, create.tracks)
                } catch (e: ServerException) {
                    if (e.code != 409) throw e // Already there: an earlier try got through.
                }
            }
            KIND_ADD -> api.addToPlaylist(row.playlistId, ApiJson.decodeFromString(AddPayload.serializer(), row.payload).tracks)
            KIND_REMOVE -> api.removeFromPlaylist(row.playlistId, ApiJson.decodeFromString(ListSerializer(String.serializer()), row.payload))
            KIND_RENAME -> api.renamePlaylist(row.playlistId, ApiJson.decodeFromString(String.serializer(), row.payload))
            KIND_DELETE -> try {
                api.deletePlaylist(row.playlistId)
            } catch (e: ServerException) {
                if (e.code != 404) throw e
            }
            KIND_LEAVE -> {
                val who = ApiJson.decodeFromString(String.serializer(), row.payload).ifBlank { me()?.id ?: api.me().user.id }
                try {
                    api.unsharePlaylist(row.playlistId, who)
                } catch (e: ServerException) {
                    if (e.code != 404) throw e // Already gone (deleted, or taken off by its owner).
                }
            }
        }
    }

    private suspend fun store(playlist: Playlist, keepOffline: Boolean? = null) {
        val summary = playlist.summary
        val before = playlists.get(summary.id)
        val keep = keepOffline ?: before?.keepOffline ?: false
        playlists.replace(
            PlaylistRow(
                summary.id, summary.name, summary.revision, summary.updatedAt, ApiJson.encodeToString(ListSerializer(String.serializer()), summary.artwork), keep,
                encodeSharing(summary.sharing()),
                maxOf(before?.playedAt ?: 0, summary.playedAt ?: 0),
            ),
            playlist.entries.mapIndexed { i, e -> entryRow(summary.id, e.entryId, i, e.track, e.addedAt, e.addedBy) },
        )
    }

    private suspend fun queue(kind: String, playlistId: String, payload: String) {
        pending.add(PendingRow(kind = kind, playlistId = playlistId, payload = payload, createdAt = clock()))
        onChanged()
    }

    private fun entryRow(playlistId: String, entryId: String, position: Int, track: ApiTrack, addedAt: Long, addedBy: PlaylistPerson? = null) =
        EntryRow(
            playlistId, entryId, position, ApiJson.encodeToString(ApiTrack.serializer(), track), addedAt,
            addedBy?.let { ApiJson.encodeToString(PlaylistPerson.serializer(), it) },
        )

    private fun EntryRow.toEntry(): Entry? = runCatching {
        Entry(
            entryId,
            ApiJson.decodeFromString(ApiTrack.serializer(), track),
            addedBy?.let { runCatching { ApiJson.decodeFromString(PlaylistPerson.serializer(), it) }.getOrNull() },
        )
    }.getOrNull()

    private fun PlaylistRow.info(count: Int): PlaylistInfo {
        val sharing = sharing() ?: Sharing()
        return PlaylistInfo(
            id, name, count,
            runCatching { ApiJson.decodeFromString(ListSerializer(String.serializer()), artwork) }.getOrDefault(emptyList()),
            keepOffline,
            sharing.mine,
            sharing.owner,
            sharing.members,
        )
    }

    private fun PlaylistRow.sharing(): Sharing? = sharing?.let { runCatching { ApiJson.decodeFromString(Sharing.serializer(), it) }.getOrNull() }

    private fun PlaylistSummary.sharing() = Sharing(mine, owner, members)

    private fun encodeSharing(sharing: Sharing) = ApiJson.encodeToString(Sharing.serializer(), sharing)

    /** Whose a playlist is, and who it's shared with (kept in PlaylistRow.sharing). */
    @Serializable
    data class Sharing(val mine: Boolean = true, val owner: PlaylistPerson? = null, val members: List<PlaylistPerson> = emptyList()) {
        val shared: Boolean get() = !mine || members.isNotEmpty()
    }

    @Serializable private data class CreatePayload(val name: String, val tracks: List<ApiTrack>)
    @Serializable private data class AddPayload(val tracks: List<ApiTrack>, val localIds: List<String>)

    companion object {
        private const val TAG = "Library"
        const val KIND_CREATE = "create"
        const val KIND_ADD = "add"
        const val KIND_REMOVE = "remove"
        const val KIND_RENAME = "rename"
        const val KIND_DELETE = "delete"
        /** Leaving a playlist someone else shared (its payload is the person's own id, if known). */
        const val KIND_LEAVE = "leave"
        private val random = SecureRandom()

        fun newId(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also(random::nextBytes))

        /** A Pandora station track's link expires, so it's kept as the song itself. */
        fun asSong(track: ApiTrack): ApiTrack =
            if (track.isStationTrack) track.copy(sourceId = "song:" + track.sourceId.substringAfterLast(':'), via = null) else track

        /** Whether [e] means the server couldn't be reached (rather than a refusal). */
        fun isOffline(e: Throwable): Boolean = e is IOException && e !is ServerException
    }
}
