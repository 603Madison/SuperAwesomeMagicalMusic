package com.music.server.lite

import com.music.server.discover.CuratedSummary
import com.music.server.playlists.keepableTrack
import io.ktor.http.encodeURLParameter

/** The playlists the server makes: for this person, and every decade's and year's top hits. */
internal suspend fun Lite.discoverPage() {
    val sections = services.discover.page(user)
    page("Discover") {
        h1("Discover")
        for (section in sections) {
            h2(section.title)
            curatedRows(this, section.playlists)
        }
    }
}

internal fun Lite.curatedRows(h: Html, playlists: List<CuratedSummary>) = with(h) {
    if (playlists.isEmpty()) return@with
    el("ul", "class" to "rows") {
        for (p in playlists) el("li") {
            el("a", "href" to "/lite/discover/${p.id.encodeURLParameter()}") {
                cover(art.wrap(p.artwork.firstOrNull()))
                el("span", "class" to "tx") {
                    el("b") { text(p.name) }
                    el("small") { text(if (p.kind == "personal") "Made for you" else "${p.count} songs") }
                }
            }
        }
    }
}

internal suspend fun Lite.curatedPage() {
    val playlist = services.discover.playlist(user, call.parameters["id"].orEmpty())
    val songs = playlist.tracks.map(art::outgoing)
    page(playlist.summary.name) {
        h1(playlist.summary.name)
        el("p", "class" to "muted") { text("${playlist.summary.description} · ${songs.size} songs") }
        if (songs.isEmpty()) {
            notice("Nothing to put here yet: it fills up as you listen to more music.")
            return@page
        }
        playAll(songs.firstOrNull())
        post("/lite/discover/${playlist.summary.id.encodeURLParameter()}/save") {
            el("button", "class" to "btn", "type" to "submit") { text("Save to my playlists") }
        }
        tracks(songs, numbered = true)
    }
}

internal suspend fun Lite.saveCurated() {
    form()
    val playlist = services.discover.playlist(user, call.parameters["id"].orEmpty())
    val kept = services.playlists.create(user.id, playlist.summary.name, "", playlist.tracks.mapNotNull { keepableTrack(art, art.outgoing(it)) })
    seeOther("/lite/playlist/${kept.summary.id.encodeURLParameter()}?done=created")
}
