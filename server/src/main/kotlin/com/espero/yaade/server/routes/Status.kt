package com.espero.yaade.server.routes

import com.espero.yaade.VERSION
import io.vertx.ext.web.RoutingContext
import io.vertx.kotlin.core.json.json
import io.vertx.kotlin.core.json.obj

fun health(ctx: RoutingContext) {
    ctx.json(
        json {
            obj(
                "status" to "ok",
                // NOTE: "version" keeps reporting the REST contract, exactly as it
                // always has, so existing consumers of this endpoint are unaffected.
                // The product version is additive, under "server".
                "version" to "v1",
                "server" to VERSION
            )
        }
    )
}
