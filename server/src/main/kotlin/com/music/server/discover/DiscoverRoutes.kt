package com.music.server.discover

import com.music.server.Services
import com.music.server.auth.requireUser
import com.music.server.music.Artwork
import io.ktor.http.HttpHeaders
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route

/** The playlists the server makes: the Discover page's, and each one's songs. */
fun Route.discoverRoutes(services: Services) {
    route("/api/discover") {
        get {
            val user = call.requireUser(services)
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(services.discover.page(user).map { section -> section.copy(playlists = section.playlists.map { it.out(services.artwork) }) })
        }

        get("/{id}") {
            val user = call.requireUser(services)
            val playlist = services.discover.playlist(user, call.parameters["id"].orEmpty())
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(CuratedPlaylist(playlist.summary.out(services.artwork), playlist.tracks.map(services.artwork::outgoing)))
        }
    }
}

internal fun CuratedSummary.out(art: Artwork) = copy(artwork = artwork.mapNotNull(art::wrap))
