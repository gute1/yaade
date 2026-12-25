package com.espero.yaade.server.routes

import com.espero.yaade.ASSETS_PATH
import com.espero.yaade.db.DaoManager
import com.espero.yaade.model.db.ConfigDb
import com.espero.yaade.server.errors.ServerError
import io.netty.handler.codec.http.HttpResponseStatus
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.ext.web.RoutingContext
import io.vertx.kotlin.coroutines.coAwait
import java.nio.file.Files
import java.nio.file.Paths

class BrandingRoute(private val daoManager: DaoManager) {

    init {
        Files.createDirectories(Paths.get(ASSETS_PATH))
    }

    /**
     * Deliberately unauthenticated: the login page has to render the branding
     * before anybody has a session. Only the two branding strings are returned,
     * never the raw config row.
     */
    suspend fun getBranding(ctx: RoutingContext) {
        val config = daoManager.configDao.getByName(ConfigDb.BRANDING_CONFIG)?.getConfig()
            ?: JsonObject()
        val response = JsonObject()
            .put("title", config.getString("title") ?: "")
            .put("logo", config.getString("logo") ?: "")
        ctx.end(response.encode()).coAwait()
    }

    /**
     * Serves a branding image by name, unauthenticated for the same reason as
     * [getBranding]. The data volume wins over the images baked into the web root
     * at build time, so an operator can override a bundled logo by dropping a file
     * of the same name into the volume.
     */
    suspend fun getAsset(ctx: RoutingContext) {
        val name = ctx.pathParam("name")
            ?: throw ServerError(HttpResponseStatus.BAD_REQUEST.code(), "No asset name provided")
        if (!isValidAssetName(name)) {
            throw ServerError(
                HttpResponseStatus.BAD_REQUEST.code(),
                "Invalid asset name: $name"
            )
        }

        // NOTE: isValidAssetName already rules out separators and traversal. This
        // re-checks the resolved path against the base directory anyway, so a
        // future change to the pattern cannot silently turn into a path escape.
        val base = Paths.get(ASSETS_PATH).toAbsolutePath().normalize()
        val onDisk = base.resolve(name).normalize()
        if (!onDisk.startsWith(base)) {
            throw ServerError(HttpResponseStatus.BAD_REQUEST.code(), "Invalid asset name: $name")
        }

        ctx.response().putHeader("Content-Type", contentTypeFor(name))

        if (Files.isRegularFile(onDisk)) {
            ctx.response().sendFile(onDisk.toString()).coAwait()
            return
        }

        val bundled = javaClass.getResourceAsStream("/webroot/$name")
            ?: throw ServerError(
                HttpResponseStatus.NOT_FOUND.code(),
                "Asset not found: $name"
            )
        val bytes = bundled.use { it.readBytes() }
        ctx.response().end(Buffer.buffer(bytes)).coAwait()
    }

    /**
     * Names available in the data volume, so the settings UI can offer them rather
     * than making an admin remember exact file names. Bundled web-root images are
     * not listed: they live inside the jar and cannot be enumerated reliably.
     */
    suspend fun listAssets(ctx: RoutingContext) {
        val names = (Paths.get(ASSETS_PATH).toFile().listFiles() ?: emptyArray())
            .filter { it.isFile }
            .map { it.name }
            .filter { isValidAssetName(it) }
            .sorted()
        ctx.end(JsonObject().put("assets", JsonArray(names)).encode()).coAwait()
    }

    companion object {

        const val MAX_TITLE_LENGTH = 64

        /**
         * A bare file name: no directory separators, and the leading character class
         * rules out both hidden files and the ".." traversal segment.
         */
        private val SAFE_ASSET_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$")

        private val CONTENT_TYPES = mapOf(
            "png" to "image/png",
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "gif" to "image/gif",
            "svg" to "image/svg+xml",
            "ico" to "image/x-icon",
            "webp" to "image/webp"
        )

        fun isValidAssetName(name: String): Boolean {
            return name.length <= 128 && SAFE_ASSET_NAME.matches(name)
        }

        private fun contentTypeFor(name: String): String {
            val extension = name.substringAfterLast('.', "").lowercase()
            return CONTENT_TYPES[extension] ?: "application/octet-stream"
        }
    }
}
