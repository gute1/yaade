package com.espero.yaade.server.routes

import com.espero.yaade.db.DaoManager
import com.espero.yaade.model.db.CollectionDb
import com.espero.yaade.model.db.GitSourceDb
import com.espero.yaade.server.errors.ServerError
import com.espero.yaade.server.utils.hashWithSHA256
import com.espero.yaade.services.git.*
import io.netty.handler.codec.http.HttpResponseStatus
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.impl.logging.LoggerFactory
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.ext.web.RoutingContext
import io.vertx.kotlin.coroutines.coAwait
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Callable
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class GitSourceRoute(
    private val daoManager: DaoManager,
    private val vertx: Vertx,
    private val syncService: GitSyncService
) {

    private val log = LoggerFactory.getLogger(GitSourceRoute::class.java)

    suspend fun create(ctx: RoutingContext) {
        val body = ctx.body().asJsonObject()
        val source = GitSourceDb()
        source.ownerId = ctx.user().principal().getLong("id")
        source.url = required(body, "url")
        source.branch = required(body, "branch")
        source.path = body.getString("path")?.trim() ?: ""
        source.username = body.getString("username")?.trim() ?: ""
        source.token = body.getString("token")?.trim() ?: ""

        val existing = body.getLong("collectionId")?.let { getCollection(ctx, it) }
        assertEditable(existing)
        val parentId = body.getLong("parentId")
        if (parentId != null) assertEditable(getCollection(ctx, parentId))
        if (existing != null && CollectionExporter(daoManager).paths(existing)
                .collections.values.any { it.isFromGit() }
        ) {
            throw badRequest("A collection inside this one is already connected to git")
        }
        val secret = newWebhookSecret(source)
        val groups = body.getJsonArray("groups")?.map { it.toString() } ?: listOf()

        val result = blocking { syncService.connect(source, existing, groups, parentId) }
        ctx.end(describe(source).put("webhookSecret", secret).put("result", result.toJson()).encode())
    }

    suspend fun get(ctx: RoutingContext) {
        ctx.end(describe(getSource(ctx)).encode())
    }

    suspend fun update(ctx: RoutingContext) {
        val source = getSource(ctx)
        val body = ctx.body().asJsonObject()
        val url = body.getString("url")?.trim() ?: source.url
        val token = body.getString("token")?.trim()
        if (url != source.url && source.token.isNotEmpty() && token == null) {
            // otherwise anyone who can edit the connection could send the stored
            // token to a server of their own
            throw badRequest("Enter the token again when you change the repository address")
        }
        blocking {
            // checked before saving, so that a typo is not stored as the connection
            GitClient.validateUrl(url)
            val branch = body.getString("branch")?.trim() ?: source.branch
            GitClient.validateBranch(branch)
            source.path = GitClient.normalizePath(body.getString("path") ?: source.path)
            source.url = url
            source.branch = branch
            source.username = body.getString("username")?.trim() ?: source.username
            if (token != null) source.token = token
            daoManager.gitSourceDao.update(source)
            body.getJsonArray("groups")?.let { groups ->
                syncService.setGroups(source, groups.map { it.toString() })
            }
        }
        val result = blocking { syncService.sync(source.id, true) }
        ctx.end(describe(getSource(ctx)).put("result", result.toJson()).encode())
    }

    suspend fun sync(ctx: RoutingContext) {
        val source = getSource(ctx)
        val result = blocking { syncService.sync(source.id, true) }
        ctx.end(describe(getSource(ctx)).put("result", result.toJson()).encode())
    }

    suspend fun resetWebhookSecret(ctx: RoutingContext) {
        val source = getSource(ctx)
        val secret = newWebhookSecret(source)
        daoManager.gitSourceDao.update(source)
        ctx.end(describe(source).put("webhookSecret", secret).encode())
    }

    suspend fun disconnect(ctx: RoutingContext) {
        val source = getSource(ctx)
        blocking { syncService.disconnect(source) }
        ctx.end()
    }

    /**
     * Called by the git server after a push, without a session. The secret arrives
     * the way GitLab sends it. The answer does not wait for the sync, because git
     * servers give up on slow webhooks and disable them.
     */
    suspend fun webhook(ctx: RoutingContext) {
        val source = daoManager.gitSourceDao.getById(ctx.pathParam("id").toLong())
        val secret = ctx.request().getHeader("X-Gitlab-Token") ?: ""
        if (source == null || !MessageDigest.isEqual(
                hashWithSHA256(secret).toByteArray(), source.webhookSecretHash.toByteArray()
            )
        ) {
            throw ServerError(HttpResponseStatus.UNAUTHORIZED.code(), "Invalid webhook token")
        }
        val ref = try {
            ctx.body()?.asJsonObject()?.getString("ref")
        } catch (e: Exception) {
            null
        }
        if (ref != null && ref != "refs/heads/${source.branch}") {
            ctx.end(JsonObject().put("status", "ignored").encode())
            return
        }
        vertx.executeBlocking(Callable { syncService.sync(source.id, false) }, false)
            .onSuccess { log.info("Git source ${source.id}: synced ${it.commit}, changed: ${it.changed}") }
            .onFailure { log.warn("Git source ${source.id}: sync failed: ${it.message}") }
        ctx.response().setStatusCode(HttpResponseStatus.ACCEPTED.code())
        ctx.end(JsonObject().put("status", "accepted").encode())
    }

    suspend fun exportFiles(ctx: RoutingContext) {
        val collection = getCollection(ctx, ctx.pathParam("id").toLong())
        val zip = blocking {
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                CollectionExporter(daoManager).export(collection).forEach { (path, content) ->
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(content.toByteArray())
                    zip.closeEntry()
                }
            }
            out.toByteArray()
        }
        ctx.response()
            .putHeader("Content-Type", "application/zip")
            .putHeader("Content-Disposition", "attachment; filename=\"collection-${collection.id}.zip\"")
        ctx.end(Buffer.buffer(zip)).coAwait()
    }

    private fun describe(source: GitSourceDb): JsonObject =
        source.toJson()
            .put("webhookPath", "/api/git-sources/${source.id}/webhook")
            .put("missingSecrets", syncService.missingSecrets(source))
            .put(
                "groups", daoManager.collectionDao.getById(source.collectionId)
                    ?.jsonData()?.getJsonArray("groups") ?: JsonArray()
            )

    private suspend fun <T> blocking(block: () -> T): T {
        try {
            // unordered: a slow git server must not hold up other blocking work
            return vertx.executeBlocking(Callable { block() }, false).coAwait()
        } catch (e: GitException) {
            throw badRequest(e.message ?: "git failed")
        } catch (e: CollectionFilesException) {
            throw badRequest(e.message ?: "Invalid files")
        }
    }

    private fun newWebhookSecret(source: GitSourceDb): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        val secret = bytes.joinToString("") { "%02x".format(it) }
        source.webhookSecretHash = hashWithSHA256(secret)
        return secret
    }

    private fun getSource(ctx: RoutingContext): GitSourceDb {
        val id = ctx.pathParam("id").toLong()
        val source = daoManager.gitSourceDao.getById(id)
            ?: throw ServerError(HttpResponseStatus.NOT_FOUND.code(), "No git source found for id: $id")
        getCollection(ctx, source.collectionId)
        return source
    }

    private fun getCollection(ctx: RoutingContext, id: Long): CollectionDb {
        val user = daoManager.userDao.getById(ctx.user().principal().getLong("id"))
            ?: throw ServerError(HttpResponseStatus.FORBIDDEN.code(), "User is not logged in")
        return daoManager.collectionDao.getById(id)?.takeIf { it.canRead(user) }
            ?: throw ServerError(HttpResponseStatus.NOT_FOUND.code(), "No collection found for id: $id")
    }

    private fun required(body: JsonObject, key: String): String =
        body.getString(key)?.trim()?.ifEmpty { null } ?: throw badRequest("$key is required")

    private fun badRequest(message: String) =
        ServerError(HttpResponseStatus.BAD_REQUEST.code(), message)
}
