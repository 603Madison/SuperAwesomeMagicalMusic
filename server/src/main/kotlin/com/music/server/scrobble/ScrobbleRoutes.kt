package com.music.server.scrobble

import com.music.server.Services
import com.music.server.auth.requireUser
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.route

/** Each person's own scrobbling. */
fun Route.scrobbleRoutes(services: Services) {
    route("/api/me/scrobbling") {
        get { call.respond(services.scrobbles.view(call.requireUser(services).id)) }
        put {
            val user = call.requireUser(services)
            val anyAddress = user.isAdmin || services.settings.get().allowPersonalSources
            call.respond(services.scrobbles.change(user, call.receive<ScrobbleChange>(), anyAddress))
        }
        delete {
            val user = call.requireUser(services)
            services.scrobbles.disconnect(user.id)
            call.respond(services.scrobbles.view(user.id))
        }
    }
}
