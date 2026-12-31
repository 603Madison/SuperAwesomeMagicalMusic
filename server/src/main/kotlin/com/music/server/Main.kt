package com.music.server

import com.music.player.net.Http
import com.music.server.discover.Charts
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.io.File
import java.time.LocalDate
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val config = ServerConfig.fromEnvironment()
    when (args.firstOrNull()) {
        null, "serve" -> serve(config)
        "reset-admin-password" -> {
            // For when the break-glass password is lost: `samm-server reset-admin-password [new]`.
            val services = Services.open(config)
            val (username, password) = runBlocking { services.resetBreakGlass(args.getOrNull(1)) }
            println("The break-glass admin $username now has the password: $password")
            services.close()
        }
        "backup" -> {
            // A copy of the database now, before an update say: `samm-server backup` (the server may be running).
            val services = Services.open(config)
            println("Backed up to ${runBlocking { services.backups.make() }}")
            services.close()
        }
        // For the project itself: the year-end charts that come with the server.
        "make-charts" -> {
            val file = args.getOrNull(1)?.let(::File) ?: error("Which file?")
            val from = args.getOrNull(2)?.toInt() ?: 1950
            runBlocking { Charts.make(Http.createClient(), file, from, args.getOrNull(3)?.toInt() ?: LocalDate.now().year) }
            exitProcess(0)
        }
        "version", "--version" -> println(Services.version)
        else -> {
            System.err.println("Usage: samm-server [serve | reset-admin-password [password] | backup | version]")
            exitProcess(2)
        }
    }
}

private fun serve(config: ServerConfig) {
    val log = LoggerFactory.getLogger("samm")
    val services = Services.open(config)
    runBlocking { services.bootstrap() }
    // Songs imported playlists named that weren't found are looked for again every few hours.
    services.missingFinder.start()
    // Listen learns the libraries' songs in the background.
    services.listen.start()
    // Every library song, kept in memory: finding a song's library copy is instant.
    services.libraryIndex.start()
    services.preloader.start()
    services.backups.start(services.scope)
    services.scrobbles.start()
    // A new year's top hits, once they're out.
    services.discover.charts.start(services.scope)
    // Sonos speakers and Music Assistant players join people's devices.
    services.speakers.start()
    log.info("SuperAwesomeMagicalMusic server {} listening on {}:{}, data in {}", Services.version, config.host, config.port, config.dataDir)
    val server = embeddedServer(Netty, port = config.port, host = config.host) { module(services) }
    Runtime.getRuntime().addShutdownHook(
        Thread {
            server.stop(1_000, 5_000)
            services.close()
        },
    )
    server.start(wait = true)
}
