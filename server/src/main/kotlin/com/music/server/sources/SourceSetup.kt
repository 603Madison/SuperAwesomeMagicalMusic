package com.music.server.sources

import com.music.player.lidarr.LidarrClient
import com.music.player.net.Http
import com.music.server.util.NetworkGuard
import com.music.player.net.HttpException
import com.music.player.settings.JellyfinConfig
import com.music.player.settings.LidarrConfig
import com.music.player.settings.QobuzConfig
import com.music.player.settings.SiriusXmConfig
import com.music.player.settings.SubsonicAuth
import com.music.player.settings.SubsonicConfig
import com.music.player.settings.TranscodeCodec
import com.music.player.sources.MusicLibrary
import com.music.player.sources.MusicSource
import com.music.player.sources.jellyfin.JellyfinSource
import com.music.player.sources.qobuz.QobuzSource
import com.music.player.sources.radio.RadioBrowserClient
import com.music.player.sources.siriusxm.SiriusXmClient
import com.music.player.sources.subsonic.SubsonicSource
import com.music.player.sources.youtube.YouTubeMusicSource
import com.music.server.ApiError
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** One thing to fill in when adding a source, for the web player's forms. */
@Serializable
data class FieldSpec(
    val key: String,
    val label: String,
    /** text, url, password, bool or select. */
    val type: String = "text",
    val required: Boolean = false,
    /** Never sent back; left empty when editing, it keeps what's saved. */
    val secret: Boolean = false,
    val help: String? = null,
    val options: List<String>? = null,
    val default: String? = null,
)

@Serializable
data class KindSpec(val kind: SourceKind, val label: String, val description: String, val fields: List<FieldSpec>)

/**
 * Adding and changing sources: what each kind asks for, and signing in to the service so only
 * what's needed is kept (Jellyfin's token rather than the password, for one).
 */
class SourceSetup(private val http: OkHttpClient) {
    private val lidarr = LidarrClient(http)

    /**
     * For setting up a source someone added for themselves: every connection it makes is checked,
     * not only the address as typed (a name can point somewhere else by the time it's used).
     */
    private val guarded: OkHttpClient by lazy { http.newBuilder().addNetworkInterceptor(NetworkGuard.interceptor(NetworkGuard.Reach.NO_LOOPBACK)).build() }

    val kinds: List<KindSpec> = listOf(
        KindSpec(
            SourceKind.JELLYFIN, "Jellyfin",
            "Your music library. Songs from any service are looked for here first.",
            listOf(
                FieldSpec("serverUrl", "Server address", "url", required = true, help = "e.g. https://jellyfin.example.com"),
                FieldSpec("username", "Username", required = true),
                FieldSpec("password", "Password", "password", secret = true, help = "Used once to sign in; only Jellyfin's sign-in token is kept."),
                FieldSpec("transcodeCodec", "Format for lower bitrates", "select", options = TranscodeCodec.entries.map { it.name }, default = "MP3"),
            ),
        ),
        KindSpec(
            SourceKind.SUBSONIC, "Subsonic",
            "Your music library on a server that speaks the Subsonic API: Navidrome, Gonic, Airsonic, Ampache, LMS, Nextcloud Music and others. " +
                "Songs from any service are looked for here first.",
            listOf(
                FieldSpec("serverUrl", "Server address", "url", required = true, help = "e.g. https://navidrome.example.com"),
                FieldSpec("username", "Username", help = "Not needed with an API key"),
                FieldSpec(
                    "password", "Password", "password", secret = true,
                    help = "Kept (encrypted), as every request is signed with it. Only a token made from it is sent, unless the server can't check tokens.",
                ),
                FieldSpec("apiKey", "API key", "password", secret = true, help = "Instead of a username and password, on servers that give out API keys"),
            ),
        ),
        KindSpec(
            SourceKind.YOUTUBE_MUSIC, "YouTube Music",
            "YouTube Music's catalogue, without an account.",
            emptyList(),
        ),
        KindSpec(
            SourceKind.SIRIUSXM, "SiriusXM",
            "Live channels, Xtra channels and Pandora artist stations, with your SiriusXM streaming account.",
            listOf(
                FieldSpec("username", "Email or username", required = true),
                FieldSpec("password", "Password", "password", required = true, secret = true, help = "Kept (encrypted) so the server can sign in again when SiriusXM's session ends."),
            ),
        ),
        KindSpec(
            SourceKind.RADIO, "Radio",
            "Tens of thousands of local and internet radio stations from Radio Browser, by name or near you.",
            emptyList(),
        ),
        KindSpec(
            SourceKind.TUNER, "FM tuner",
            "Local FM and HD Radio stations, from a SuperAwesomeMagicalMusic tuner (a Raspberry Pi with RTL-SDR dongles) on your network, " +
                "with what's playing. They're listed with the other radio stations; one that's also online plays from the tuner while it's clear, " +
                "and from the internet while it's static.",
            listOf(
                FieldSpec("serverUrl", "Tuner address", "url", required = true, help = "e.g. http://raspberrypi.local:5004"),
                FieldSpec("token", "Token", "password", secret = true, help = "The tuner's TUNER_TOKEN, if it has one"),
            ),
        ),
        KindSpec(
            SourceKind.AUDD, "AudD",
            "For Listen: recognises songs that aren't in your library, from what the microphone hears. " +
                "Your own library is always tried first; only then is the recording sent to AudD.",
            listOf(
                FieldSpec("apiToken", "API token", "password", required = true, secret = true, help = "From dashboard.audd.io. AudD gives 300 recognitions free, then charges per recognition."),
            ),
        ),
        KindSpec(
            SourceKind.LIDARR, "Lidarr",
            "Adds artists to Lidarr when their songs are played from outside your library.",
            listOf(
                FieldSpec("serverUrl", "Server address", "url", required = true, help = "e.g. https://lidarr.example.com"),
                FieldSpec("apiKey", "API key", "password", required = true, secret = true, help = "Lidarr: Settings > General > Security"),
                FieldSpec("autoAddArtists", "Add artists automatically", "bool", default = "true"),
                FieldSpec("searchForMissingAlbums", "Search for their albums straight away", "bool", default = "true"),
            ),
        ),
    ) + com.music.server.speakers.SpeakerSetup.kinds

    /**
     * The settings and secrets to save for [kind] from what was filled in, signing in where the
     * service needs it. [previous] is the source being changed: secrets left empty keep its values.
     */
    /**
     * The settings and secrets for a source of [kind] from [fields]. [untrusted]: added by someone
     * who isn't an admin, so it may not point at the server's own machine (see [NetworkGuard]).
     */
    suspend fun configure(kind: SourceKind, id: String, fields: JsonObject, previous: StoredSource?, untrusted: Boolean = false): Pair<JsonObject, JsonObject> {
        fun url(raw: String): String = checkedUrl(raw, untrusted)
        val http = if (untrusted) guarded else this.http
        val lidarr = if (untrusted) LidarrClient(guarded) else this.lidarr
        fun text(key: String): String? = (fields[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        fun bool(key: String, default: Boolean): Boolean =
            (fields[key] as? JsonPrimitive)?.let { it.booleanOrNull ?: it.contentOrNull?.toBooleanStrictOrNull() } ?: previous?.settingBool(key, default) ?: default
        fun required(key: String, label: String): String = text(key) ?: previous?.setting(key) ?: throw ApiError.badRequest("$label is needed")

        return when (kind) {
            SourceKind.JELLYFIN -> {
                val serverUrl = url(required("serverUrl", "The server address"))
                val username = required("username", "The username")
                val codec = text("transcodeCodec")?.let { name -> TranscodeCodec.entries.firstOrNull { it.name == name } }
                    ?: previous?.setting("transcodeCodec")?.let { name -> TranscodeCodec.entries.firstOrNull { it.name == name } }
                    ?: TranscodeCodec.MP3
                val password = text("password")
                val sameAccount = previous != null && previous.setting("serverUrl") == serverUrl && previous.setting("username") == username
                val config = if (password == null && sameAccount && previous.secret("accessToken").isNotEmpty()) {
                    JellyfinConfig(serverUrl, username, previous.setting("userId").orEmpty(), previous.secret("accessToken"))
                } else {
                    if (password == null) throw ApiError.badRequest("The password is needed to sign in to Jellyfin")
                    val signIn = JellyfinSource(http, config = { JellyfinConfig() }, deviceId = { deviceId(id) })
                    service("Jellyfin") { signIn.authenticate(serverUrl, username, password) }
                }
                buildJsonObject {
                    put("serverUrl", config.serverUrl)
                    put("username", config.username)
                    put("userId", config.userId)
                    put("transcodeCodec", codec.name)
                } to buildJsonObject { put("accessToken", config.accessToken) }
            }
            SourceKind.SUBSONIC -> {
                val serverUrl = url(required("serverUrl", "The server address"))
                val username = text("username") ?: previous?.setting("username")
                val sameServer = previous != null && previous.setting("serverUrl") == serverUrl
                val sameAccount = sameServer && previous.setting("username") == username
                // What's typed now wins: a new password drops a saved API key, and the other way round.
                val newPassword = text("password")
                val newKey = text("apiKey")
                val apiKey = newKey ?: previous?.secret("apiKey")?.ifEmpty { null }?.takeIf { sameServer && newPassword == null }
                val password = newPassword ?: previous?.secret("password")?.ifEmpty { null }?.takeIf { sameAccount && newKey == null }
                if (apiKey == null && (username == null || password == null)) throw ApiError.badRequest("A username and password, or an API key, are needed")
                val (config, server) = service("The Subsonic server") {
                    SubsonicSource(http, config = { SubsonicConfig() }).connect(SubsonicConfig(serverUrl, username.orEmpty(), password.orEmpty(), apiKey.orEmpty()))
                }
                buildJsonObject {
                    put("serverUrl", serverUrl)
                    username?.let { put("username", it) }
                    put("auth", config.auth.name)
                    server.displayName?.let { put("serverName", it) }
                } to buildJsonObject {
                    if (config.auth == SubsonicAuth.API_KEY) put("apiKey", config.apiKey) else put("password", config.password)
                }
            }
            // Qobuz's API only works with keys Qobuz gives its partners, so it can't be set up here.
            SourceKind.QOBUZ -> throw ApiError.badRequest("Qobuz can't be added: its API needs an app ID and secret that Qobuz only gives its partners")
            SourceKind.YOUTUBE_MUSIC, SourceKind.RADIO -> JsonObject(emptyMap()) to JsonObject(emptyMap())
            SourceKind.SIRIUSXM -> {
                val username = required("username", "The username")
                val password = text("password") ?: previous?.secret("password")?.ifEmpty { null } ?: throw ApiError.badRequest("The password is needed")
                val config = SiriusXmConfig(username, password)
                val channels = service("SiriusXM") {
                    SiriusXmClient(http, credentials = { config }, loadSession = { null }, saveSession = {}).verify(config)
                }
                if (channels == 0) throw ApiError.badRequest("SiriusXM signed in but listed no channels")
                buildJsonObject { put("username", username) } to buildJsonObject { put("password", password) }
            }
            SourceKind.TUNER -> {
                val serverUrl = url(required("serverUrl", "The tuner's address"))
                val token = text("token") ?: previous?.secret("token")?.ifEmpty { null }
                val status = service("The tuner") { com.music.server.tuner.TunerClient(http, serverUrl, token).status() }
                if (status.tuners.isEmpty()) throw ApiError.badRequest("The tuner answered, but has no dongles")
                buildJsonObject { put("serverUrl", serverUrl) } to buildJsonObject { token?.let { put("token", it) } }
            }
            SourceKind.AUDD -> {
                val token = text("apiToken") ?: previous?.secret("apiToken")?.ifEmpty { null } ?: throw ApiError.badRequest("The API token is needed")
                service("AudD") { com.music.server.listen.AudD(http).check(token) }
                JsonObject(emptyMap()) to buildJsonObject { put("apiToken", token) }
            }
            SourceKind.SONOS, SourceKind.MUSIC_ASSISTANT -> com.music.server.speakers.SpeakerSetup.configure(kind, fields, previous, http, ::url, untrusted)
            SourceKind.LIDARR -> {
                val serverUrl = url(required("serverUrl", "The server address"))
                val apiKey = text("apiKey") ?: previous?.secret("apiKey")?.ifEmpty { null } ?: throw ApiError.badRequest("The API key is needed")
                val config = LidarrConfig(serverUrl = serverUrl, apiKey = apiKey)
                service("Lidarr") { lidarr.testConnection(config) }
                buildJsonObject {
                    put("serverUrl", serverUrl)
                    put("autoAddArtists", bool("autoAddArtists", true))
                    put("searchForMissingAlbums", bool("searchForMissingAlbums", true))
                    (text("qualityProfileId")?.toIntOrNull() ?: previous?.settingInt("qualityProfileId"))?.let { put("qualityProfileId", it) }
                    (text("metadataProfileId")?.toIntOrNull() ?: previous?.settingInt("metadataProfileId"))?.let { put("metadataProfileId", it) }
                    (text("rootFolderPath") ?: previous?.setting("rootFolderPath"))?.let { put("rootFolderPath", it) }
                } to buildJsonObject { put("apiKey", apiKey) }
            }
        }
    }

    /** Checks that a saved source still works, with a short description of what was found. */
    suspend fun test(source: StoredSource, registry: SourceRegistry): String = when (source.kind) {
        SourceKind.LIDARR -> "Lidarr " + service("Lidarr") { lidarr.testConnection(registry.lidarrConfig(source)) }
        SourceKind.SIRIUSXM -> {
            val channels = service("SiriusXM") { registry.siriusXm(source)!!.channels(refresh = true) }
            "Working: ${channels.count { !it.locked }} channels in your subscription"
        }
        SourceKind.RADIO -> {
            val found = service("Radio Browser") { registry.radio.search("jazz", limit = 5) }
            "Working: Radio Browser answered with ${found.size} stations"
        }
        SourceKind.TUNER -> {
            val client = registry.tuner(source)!!
            val status = service("The tuner") { client.status() }
            val stations = service("The tuner") { client.stations(maxAgeMs = 0) }
            "Working: ${status.tuners.size} tuner${if (status.tuners.size == 1) "" else "s"} and ${stations.size} station${if (stations.size == 1) "" else "s"}" +
                if (stations.isEmpty()) " (scan for stations on the tuner's page)" else ""
        }
        SourceKind.AUDD -> {
            service("AudD") { com.music.server.listen.AudD(registry.http).check(source.secret("apiToken")) }
            "Working: AudD accepted the API token"
        }
        SourceKind.SUBSONIC -> {
            val subsonic = registry.music(source) as SubsonicSource
            val server = service("The Subsonic server") { subsonic.ping() }
            val found = service("The Subsonic server") { subsonic.search("love", 3) }
            val how = when {
                source.secret("apiKey").isNotEmpty() -> "with an API key"
                source.setting("auth") == SubsonicAuth.PASSWORD.name -> "as ${source.setting("username")} (with the password itself: it can't check tokens)"
                else -> "as ${source.setting("username")}"
            }
            "Working: ${server.description}, signed in $how; a test search found ${found.size} song${if (found.size == 1) "" else "s"}"
        }
        SourceKind.SONOS, SourceKind.MUSIC_ASSISTANT ->
            com.music.server.speakers.SpeakerSetup.test(source, registry.clientFor(source), discover = registry.trusted(source))
        else -> {
            val music = registry.music(source) ?: throw ApiError.badRequest("Nothing to test")
            val found = service(source.kind.label) { music.search("love", 3) }
            "Working: a test search found ${found.size} song${if (found.size == 1) "" else "s"}"
        }
    }

    private fun checkedUrl(raw: String, untrusted: Boolean): String {
        val url = Http.normalizeBaseUrl(raw)
        val parsed = url.toHttpUrlOrNull()
        if (!url.startsWith("http://") && !url.startsWith("https://") || parsed == null) {
            throw ApiError.badRequest("That isn't a web address")
        }
        NetworkGuard.refusalForHost(parsed.host, if (untrusted) NetworkGuard.Reach.NO_LOOPBACK else NetworkGuard.Reach.ANY)?.let {
            throw ApiError.badRequest("That address can't be used: ${it.removePrefix("Not allowed: ")}")
        }
        return url
    }

    companion object {
        fun deviceId(sourceId: String) = "samm-server-$sourceId"

        /** Runs a call to a service, turning its failures into a message for the person. */
        suspend fun <T> service(label: String, block: suspend () -> T): T = try {
            block()
        } catch (e: ApiError) {
            throw e
        } catch (e: HttpException) {
            throw ApiError.badRequest(
                when (e.code) {
                    401, 403 -> "$label didn't accept those details"
                    404 -> "$label wasn't found at that address"
                    else -> "$label answered HTTP ${e.code}"
                },
            )
        } catch (e: IOException) {
            throw ApiError.badRequest("Couldn't reach $label: ${e.message ?: e.javaClass.simpleName}")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ApiError.badRequest("$label: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}

/**
 * The service clients for saved sources, made once per version of each source and kept, so
 * their sign-ins and caches are shared by everyone using the source.
 */
class SourceRegistry(
    val http: OkHttpClient,
    private val store: SourceStore,
    /** Whether a person's own sources are trusted to reach anywhere (an admin's are). */
    private val ownerTrusted: (String) -> Boolean = { true },
) {
    /** For sources people added for themselves: never the server's own machine (see [NetworkGuard]). */
    private val guarded: OkHttpClient by lazy { http.newBuilder().addNetworkInterceptor(NetworkGuard.interceptor(NetworkGuard.Reach.NO_LOOPBACK)).build() }

    /** Whether [source] is shared or an admin's, so it may reach anywhere (see [NetworkGuard]). */
    fun trusted(source: StoredSource): Boolean = source.ownerId == null || ownerTrusted(source.ownerId)

    /** The client [source] fetches with: checked for someone's own source. */
    fun clientFor(source: StoredSource): OkHttpClient = if (trusted(source)) http else guarded

    private val instances = ConcurrentHashMap<String, Pair<Long, MusicSource>>()
    private val siriusXmClients = ConcurrentHashMap<String, Pair<Long, SiriusXmClient>>()
    private val tuners = ConcurrentHashMap<String, Pair<Long, com.music.server.tuner.TunerClient>>()
    /** The same for everyone (tests put their own here). */
    internal var youtube = YouTubeMusicSource(http)

    /** Radio Browser's directory, the same for everyone. */
    val radio by lazy { RadioBrowserClient(http, Http.USER_AGENT) }

    /** The signed-in SiriusXM client for a SiriusXM source; its session is kept between starts. */
    fun siriusXm(source: StoredSource): SiriusXmClient? {
        if (source.kind != SourceKind.SIRIUSXM) return null
        siriusXmClients[source.id]?.let { (at, client) -> if (at == source.updatedAt) return client }
        val config = SiriusXmConfig(source.setting("username").orEmpty(), source.secret("password"))
        val client = SiriusXmClient(
            clientFor(source),
            credentials = { config },
            loadSession = { store.loadState(source.id) },
            saveSession = { store.saveState(source.id, it) },
        )
        siriusXmClients[source.id] = source.updatedAt to client
        return client
    }

    /** The client for a tuner source (see tuner/ in this repository). */
    fun tuner(source: StoredSource): com.music.server.tuner.TunerClient? {
        if (source.kind != SourceKind.TUNER) return null
        tuners[source.id]?.let { (at, client) -> if (at == source.updatedAt) return client }
        val client = com.music.server.tuner.TunerClient(clientFor(source), source.setting("serverUrl").orEmpty(), source.secret("token").ifEmpty { null })
        tuners[source.id] = source.updatedAt to client
        return client
    }

    fun music(source: StoredSource): MusicSource? = when (source.kind) {
        SourceKind.JELLYFIN -> cached(source) {
            val config = JellyfinConfig(
                serverUrl = source.setting("serverUrl").orEmpty(),
                username = source.setting("username").orEmpty(),
                userId = source.setting("userId").orEmpty(),
                accessToken = source.secret("accessToken"),
            )
            val codec = TranscodeCodec.entries.firstOrNull { it.name == source.setting("transcodeCodec") } ?: TranscodeCodec.MP3
            JellyfinSource(clientFor(source), config = { config }, deviceId = { SourceSetup.deviceId(source.id) }, transcodeCodec = { codec })
        }
        SourceKind.QOBUZ -> cached(source) {
            val config = QobuzConfig(
                appId = source.setting("appId").orEmpty(),
                appSecret = source.secret("appSecret"),
                username = source.setting("username").orEmpty(),
                userAuthToken = source.secret("userAuthToken"),
            )
            QobuzSource(clientFor(source)) { config }
        }
        SourceKind.SUBSONIC -> cached(source) {
            val config = SubsonicConfig(
                serverUrl = source.setting("serverUrl").orEmpty(),
                username = source.setting("username").orEmpty(),
                password = source.secret("password"),
                apiKey = source.secret("apiKey"),
                auth = SubsonicAuth.entries.firstOrNull { it.name == source.setting("auth") } ?: SubsonicAuth.TOKEN,
            )
            SubsonicSource(clientFor(source), config = { config })
        }
        SourceKind.YOUTUBE_MUSIC -> youtube
        SourceKind.LIDARR, SourceKind.SIRIUSXM, SourceKind.RADIO, SourceKind.TUNER, SourceKind.AUDD -> null
        SourceKind.SONOS, SourceKind.MUSIC_ASSISTANT -> null
    }

    fun jellyfin(source: StoredSource): JellyfinSource? = music(source) as? JellyfinSource

    /** A library source's client (Jellyfin, Subsonic): what Listen learns from. */
    fun library(source: StoredSource): MusicLibrary? = music(source) as? MusicLibrary

    /**
     * [url], one of a Subsonic server's cover addresses (which carry no credentials, so they can
     * go to the apps), with the credentials of a source on that server added to fetch it; null
     * for any other address.
     */
    /**
     * Whether artwork at [url] is on the server of a shared or an admin's source (a Jellyfin on
     * this machine, say), which may be reached anywhere. Any other image address (a radio
     * station's logo, or one someone's own source handed out) mustn't reach this machine.
     */
    suspend fun artworkTrusted(url: String): Boolean {
        val wanted = url.toHttpUrlOrNull() ?: return false
        return store.all().any { source ->
            source.enabled && trusted(source) && source.setting("serverUrl")?.toHttpUrlOrNull()
                ?.let { it.host.equals(wanted.host, ignoreCase = true) && it.port == wanted.port } == true
        }
    }

    suspend fun authorizeArtwork(url: String): String? {
        if (!url.contains("/rest/getCoverArt")) return null
        for ((_, music) in instances.values) (music as? SubsonicSource)?.authorize(url)?.let { return it }
        // None made yet since the server started.
        for (source in store.all().filter { it.kind == SourceKind.SUBSONIC && it.enabled }) {
            (music(source) as? SubsonicSource)?.authorize(url)?.let { return it }
        }
        return null
    }

    fun lidarrConfig(source: StoredSource) = LidarrConfig(
        serverUrl = source.setting("serverUrl").orEmpty(),
        apiKey = source.secret("apiKey"),
        autoAddArtists = source.settingBool("autoAddArtists", true),
        qualityProfileId = source.settingInt("qualityProfileId"),
        metadataProfileId = source.settingInt("metadataProfileId"),
        rootFolderPath = source.setting("rootFolderPath"),
        searchForMissingAlbums = source.settingBool("searchForMissingAlbums", true),
    )

    fun forget(id: String) {
        instances.remove(id)
        siriusXmClients.remove(id)
        tuners.remove(id)
    }

    private fun cached(source: StoredSource, make: () -> MusicSource): MusicSource {
        val existing = instances[source.id]
        if (existing != null && existing.first == source.updatedAt) return existing.second
        return make().also { instances[source.id] = source.updatedAt to it }
    }
}
