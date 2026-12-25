package com.espero.yaade.model.db

import com.j256.ormlite.field.DataType
import com.j256.ormlite.field.DatabaseField
import com.j256.ormlite.table.DatabaseTable
import io.vertx.core.json.JsonObject

/**
 * A connection between one root collection and a folder in a git repository.
 *
 * The access token is kept in its own column and never leaves the server: [toJson]
 * only says whether one is set. The webhook secret is stored hashed, like the
 * secrets of access tokens.
 */
@DatabaseTable(tableName = "gitsources")
class GitSourceDb {

    constructor()

    @DatabaseField(generatedId = true)
    var id: Long = -1

    @DatabaseField(index = true)
    var collectionId: Long = -1

    // the user who connected the repository. Owns the items a sync creates.
    @DatabaseField
    var ownerId: Long = -1

    @DatabaseField(dataType = DataType.LONG_STRING)
    var url: String = ""

    @DatabaseField
    var branch: String = ""

    @DatabaseField(dataType = DataType.LONG_STRING)
    var path: String = ""

    @DatabaseField
    var username: String = ""

    @DatabaseField(dataType = DataType.LONG_STRING)
    var token: String = ""

    @DatabaseField
    var webhookSecretHash: String = ""

    @DatabaseField
    var lastCommit: String = ""

    // digest of the synced files, so a push that did not touch them is a no-op
    @DatabaseField
    var contentHash: String = ""

    @DatabaseField
    var lastSyncAt: Long = 0

    @DatabaseField(dataType = DataType.LONG_STRING)
    var lastError: String = ""

    fun toJson(): JsonObject {
        return JsonObject()
            .put("id", id)
            .put("collectionId", collectionId)
            .put("ownerId", ownerId)
            .put("url", url)
            .put("branch", branch)
            .put("path", path)
            .put("username", username)
            .put("hasToken", token.isNotEmpty())
            .put("lastCommit", lastCommit)
            .put("lastSyncAt", lastSyncAt)
            .put("lastError", lastError)
    }
}
