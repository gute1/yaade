package com.espero.yaade.services.git

import com.espero.yaade.db.DaoManager
import com.espero.yaade.model.db.CollectionDb
import com.espero.yaade.server.errors.ServerError
import io.netty.handler.codec.http.HttpResponseStatus
import io.vertx.core.json.JsonObject

/*
 * How rows that come from a repository are marked. Both markers live inside the
 * `data` JSON of the row, so the database schema of existing tables is unchanged:
 *   collections         data.git     = { sourceId, path, isRoot, envKeys }
 *   requests, scripts   data.gitPath = "auth/login"
 */
const val GIT_KEY = "git"
const val GIT_PATH_KEY = "gitPath"

fun CollectionDb.gitInfo(): JsonObject? = jsonData().getJsonObject(GIT_KEY)

fun CollectionDb.isFromGit(): Boolean = gitInfo() != null

fun CollectionDb.isGitRoot(): Boolean = gitInfo()?.getBoolean("isRoot") ?: false

/** Markers are only ever written by a sync, never taken from a client. */
fun JsonObject.withoutGitMarkers(): JsonObject {
    remove(GIT_KEY)
    remove(GIT_PATH_KEY)
    return this
}

fun assertEditable(collection: CollectionDb?) {
    if (collection != null && collection.isFromGit()) {
        throw ServerError(
            HttpResponseStatus.CONFLICT.code(),
            "This collection comes from git and is read-only. Change the files in the repository"
        )
    }
}

fun DaoManager.assertCollectionEditable(collectionId: Long?) {
    if (collectionId != null) assertEditable(collectionDao.getById(collectionId))
}

/**
 * Finds the request that exec("path") means in a script of [collectionId]. Paths
 * are relative to the folder of the script, or to the synced folder with a leading
 * slash, and only reach requests of the same repository folder.
 */
fun DaoManager.findRequestByGitPath(collectionId: Long, path: String): Long {
    val git = collectionDao.getById(collectionId)?.gitInfo()
        ?: throw IllegalArgumentException(
            "exec(\"$path\"): paths only work in collections that come from git, use a request id"
        )
    val target = CollectionFiles.resolve(git.getString("path"), path)
    val folder = target?.let { CollectionFiles.parentOf(it) }
    val collection = collectionDao.getAll().find {
        val info = it.gitInfo()
        info != null && info.getLong("sourceId") == git.getLong("sourceId") &&
                info.getString("path") == folder
    }
    val request = collection?.let { c ->
        requestDao.getAllInCollection(c.id).find { it.jsonData().getString(GIT_PATH_KEY) == target }
    }
    return request?.id ?: throw IllegalArgumentException("Request not found for path: $path")
}
