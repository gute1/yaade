package com.espero.yaade.services.git

import com.espero.yaade.SCRIPT_RUNNER_TIMEOUT
import com.espero.yaade.db.DaoManager
import com.espero.yaade.model.db.CollectionDb
import com.espero.yaade.model.db.GitSourceDb
import com.espero.yaade.model.db.JobScriptDb
import com.espero.yaade.model.db.RequestDb
import com.espero.yaade.services.RunGate
import com.j256.ormlite.misc.TransactionManager
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException

data class SyncResult(
    val commit: String,
    val changed: Boolean,
    val created: Int = 0,
    val updated: Int = 0,
    val deleted: Int = 0
) {

    fun toJson(): JsonObject = JsonObject()
        .put("commit", commit)
        .put("changed", changed)
        .put("created", created)
        .put("updated", updated)
        .put("deleted", deleted)
}

/**
 * Keeps a collection equal to a folder in a repository. The repository is the
 * source of truth and nothing is ever written back to it.
 *
 * A sync is all or nothing: the files are read and checked before the database is
 * touched, and the change itself is one transaction. When something is wrong the
 * collection stays as it was and the reason is stored on the source.
 *
 * Files are downloaded at any time, but they are only applied while no script is
 * running - see [RunGate].
 *
 * Everything here blocks, so call it from a worker thread. [onScriptSaved] and
 * [onScriptDeleted] keep the cron runner up to date.
 */
class GitSyncService(
    private val daoManager: DaoManager,
    private val fetcher: GitFetcher,
    private val runGate: RunGate,
    private val onScriptSaved: (JobScriptDb) -> Unit,
    private val onScriptDeleted: (Long) -> Unit
) {

    private val locks = ConcurrentHashMap<Long, Any>()

    /**
     * Connects a repository to [existing], or to a new collection when it is null.
     * Nothing is left behind if the first sync fails.
     */
    fun connect(
        source: GitSourceDb,
        existing: CollectionDb?,
        groups: List<String>,
        parentId: Long?
    ): SyncResult {
        val (snapshot, tree) = read(source)
        val events = Events()
        val result = transaction {
            val root = existing ?: CollectionDb(
                JsonObject().put("name", "").put("groups", JsonArray(groups))
                    .put("rank", daoManager.collectionDao.getAll().count {
                        it.jsonData().getLong("parentId") == parentId
                    }).apply { if (parentId != null) put("parentId", parentId) },
                source.ownerId
            ).also { daoManager.collectionDao.create(it) }
            source.collectionId = root.id
            daoManager.gitSourceDao.create(source)
            val rows = if (existing == null) emptyRows(root) else matchExisting(root, tree)
            apply(source, root, rows, snapshot, tree, events)
        }
        events.send()
        return result
    }

    /** [force] applies the files even if they did not change since the last sync. */
    fun sync(sourceId: Long, force: Boolean): SyncResult {
        // one at a time per source: a push can arrive while a sync is running
        synchronized(locks.computeIfAbsent(sourceId) { Any() }) {
            val source = daoManager.gitSourceDao.getById(sourceId)
                ?: throw GitException("The git connection no longer exists")
            val events = Events()
            try {
                val (snapshot, tree) = read(source)
                if (!force && source.contentHash == hash(snapshot)) {
                    // nothing to apply, so no reason to hold up any script
                    saveSuccess(source, snapshot)
                    return SyncResult(snapshot.commit, false)
                }
                val result = transaction {
                    // NOTE: read again, it may have been disconnected during the fetch
                    val current = daoManager.gitSourceDao.getById(sourceId)
                        ?: throw GitException("The git connection no longer exists")
                    val root = daoManager.collectionDao.getById(current.collectionId)
                        ?: throw GitException("The collection no longer exists")
                    apply(current, root, currentRows(root), snapshot, tree, events)
                }
                events.send()
                return result
            } catch (e: Exception) {
                val message = when (e) {
                    is GitException, is CollectionFilesException -> e.message ?: "Unknown error"
                    else -> "Internal error: ${e.message}"
                }
                daoManager.gitSourceDao.getById(sourceId)?.let {
                    it.lastError = message
                    it.lastSyncAt = System.currentTimeMillis()
                    daoManager.gitSourceDao.update(it)
                }
                throw e
            }
        }
    }

    /** Turns the collection into a regular, editable one. */
    fun disconnect(source: GitSourceDb) {
        transaction {
            daoManager.collectionDao.getById(source.collectionId)?.let { root ->
                val rows = currentRows(root)
                rows.collections.values.forEach {
                    it.setData(it.jsonData().withoutGitMarkers())
                    daoManager.collectionDao.update(it)
                }
                rows.requests.values.forEach {
                    it.setData(it.jsonData().withoutGitMarkers())
                    daoManager.requestDao.update(it)
                }
                rows.scripts.values.forEach {
                    it.setJsonData(it.jsonData().withoutGitMarkers())
                    daoManager.jobScriptDao.update(it)
                }
            }
            daoManager.gitSourceDao.delete(source.id)
        }
        locks.remove(source.id)
    }

    /** Permissions are managed in Yaade, and hold for the whole tree. */
    fun setGroups(source: GitSourceDb, groups: List<String>) {
        transaction {
            val root = daoManager.collectionDao.getById(source.collectionId)
                ?: throw GitException("The collection no longer exists")
            currentRows(root).collections.values.forEach {
                it.patchData(JsonObject().put("groups", JsonArray(groups)))
                daoManager.collectionDao.update(it)
            }
        }
    }

    /** Secrets that the files say are needed but nobody has set yet. */
    fun missingSecrets(source: GitSourceDb): JsonArray {
        val result = JsonArray()
        val root = daoManager.collectionDao.getById(source.collectionId) ?: return result
        currentRows(root).collections.values.forEach { collection ->
            collection.jsonData().getJsonObject("envs")?.forEach { (envName, value) ->
                val env = value as? JsonObject ?: return@forEach
                val existing = env.getJsonObject("secrets")?.fieldNames() ?: setOf()
                env.getJsonArray("secretKeys")?.filter { it !in existing }?.forEach {
                    result.add(
                        JsonObject().put("collectionId", collection.id)
                            .put("collection", collection.getName())
                            .put("env", envName)
                            .put("secret", it)
                    )
                }
            }
        }
        return result
    }

    private fun read(source: GitSourceDb): Pair<GitSnapshot, CollectionTree> {
        val snapshot = fetcher.fetch(
            GitLocation(source.url, source.branch, source.path, source.username, source.token),
            CollectionFiles::accepts
        )
        return Pair(snapshot, CollectionFiles.parse(snapshot.files))
    }

    private fun emptyRows(root: CollectionDb) =
        CollectionRows(linkedMapOf("" to root), LinkedHashMap(), LinkedHashMap())

    /**
     * The rows of an existing collection are matched to the files by the paths an
     * export would give them, so ids - which scripts, CI jobs and links refer to -
     * survive. Anything without a file would be deleted, so that is refused.
     */
    private fun matchExisting(root: CollectionDb, tree: CollectionTree): CollectionRows {
        val rows = CollectionExporter(daoManager).paths(root)
        val missing =
            (rows.collections.keys - tree.collections.map { it.path }.toSet())
                .map { "$it/" } +
                    (rows.requests.keys - tree.requests.map { it.path }.toSet())
                        .map { it + CollectionFiles.REQUEST_SUFFIX } +
                    (rows.scripts.keys - tree.scripts.map { it.path }.toSet())
                        .map { it + CollectionFiles.SCRIPT_SUFFIX }
        if (missing.isNotEmpty()) {
            val shown = missing.take(10).joinToString(", ")
            val more = if (missing.size > 10) " and ${missing.size - 10} more" else ""
            throw CollectionFilesException(
                "The folder does not have everything this collection has. Missing files: " +
                        "$shown$more. Export the collection as files and commit them first"
            )
        }
        return rows
    }

    private fun currentRows(root: CollectionDb): CollectionRows {
        val rows = CollectionRows(LinkedHashMap(), LinkedHashMap(), LinkedHashMap())
        val sourceId = root.gitInfo()?.getLong("sourceId")
        daoManager.collectionDao.getAll()
            .filter { it.gitInfo() != null && it.gitInfo()?.getLong("sourceId") == sourceId }
            .forEach { collection ->
                rows.collections[collection.gitInfo()!!.getString("path")] = collection
                daoManager.requestDao.getAllInCollection(collection.id).forEach {
                    rows.requests[it.jsonData().getString(GIT_PATH_KEY) ?: "?${it.id}"] = it
                }
                daoManager.jobScriptDao.getAllInCollection(collection.id).forEach {
                    rows.scripts[it.jsonData().getString(GIT_PATH_KEY) ?: "?${it.id}"] = it
                }
            }
        return rows
    }

    private fun apply(
        source: GitSourceDb,
        root: CollectionDb,
        rows: CollectionRows,
        snapshot: GitSnapshot,
        tree: CollectionTree,
        events: Events
    ): SyncResult {
        var created = 0
        var updated = 0
        var deleted = 0
        val rootGroups = root.jsonData().getJsonArray("groups") ?: JsonArray()
        val ids = HashMap<String, Long>()

        for (file in tree.collections) {
            val old = rows.collections[file.path]
            val oldData = old?.jsonData() ?: JsonObject()
            val data = file.data.copy()
            data.put("envs", mergeEnvs(oldData, data.getJsonObject("envs")))
            val envKeys = JsonObject()
            file.data.getJsonObject("envs").forEach { (name, env) ->
                envKeys.put(
                    name,
                    JsonArray((env as JsonObject).getJsonObject("data").fieldNames().toList())
                )
            }
            data.put(
                GIT_KEY, JsonObject()
                    .put("sourceId", source.id)
                    .put("path", file.path)
                    .put("isRoot", file.path.isEmpty())
                    .put("envKeys", envKeys)
            )
            data.put("groups", (oldData.getJsonArray("groups") ?: rootGroups).copy())
            if (file.path.isEmpty()) {
                // where the collection sits in the sidebar is up to Yaade
                for (key in listOf("parentId", "rank")) {
                    val value = oldData.getValue(key)
                    if (value == null) data.remove(key) else data.put(key, value)
                }
            } else {
                data.put("parentId", ids.getValue(CollectionFiles.parentOf(file.path)))
            }
            val id: Long
            if (old == null) {
                val row = CollectionDb(data, source.ownerId)
                daoManager.collectionDao.create(row)
                id = row.id
                created++
            } else {
                id = old.id
                if (oldData != data) {
                    old.setData(data)
                    daoManager.collectionDao.update(old)
                    updated++
                }
            }
            ids[file.path] = id
        }

        for (file in tree.requests) {
            val collectionId = ids.getValue(CollectionFiles.parentOf(file.path))
            val data = file.data.copy().put(GIT_PATH_KEY, file.path)
            val old = rows.requests[file.path]
            if (old == null) {
                daoManager.requestDao.create(RequestDb(collectionId, file.type, data))
                created++
            } else if (old.jsonData() != data || old.type != file.type) {
                old.type = file.type
                old.setData(data)
                daoManager.requestDao.update(old)
                updated++
            }
        }

        for (file in tree.scripts) {
            val collectionId = ids.getValue(CollectionFiles.parentOf(file.path))
            val data = file.data.copy().put(GIT_PATH_KEY, file.path)
            val old = rows.scripts[file.path]
            val oldData = old?.jsonData() ?: JsonObject()
            for (key in listOf("results", "lastRun")) {
                oldData.getValue(key)?.let { data.put(key, it) }
            }
            // Without this the cron runner counts from 1970 and runs a script the
            // moment its schedule appears.
            val hasSchedule = !data.getString("cronExpression").isNullOrEmpty()
            if (hasSchedule && data.getLong("lastRun") == null) {
                data.put("lastRun", System.currentTimeMillis())
            }
            if (old == null) {
                val row = JobScriptDb(collectionId, source.ownerId, data)
                daoManager.jobScriptDao.create(row)
                events.saved.add(row)
                created++
            } else if (oldData != data) {
                old.setJsonData(data)
                daoManager.jobScriptDao.update(old)
                events.saved.add(old)
                updated++
            }
        }

        (rows.scripts.keys - tree.scripts.map { it.path }.toSet()).forEach {
            val id = rows.scripts.getValue(it).id
            daoManager.jobScriptDao.delete(id)
            events.deleted.add(id)
            deleted++
        }
        (rows.requests.keys - tree.requests.map { it.path }.toSet()).forEach {
            daoManager.requestDao.delete(rows.requests.getValue(it).id)
            deleted++
        }
        (rows.collections.keys - tree.collections.map { it.path }.toSet()).forEach {
            daoManager.collectionDao.delete(rows.collections.getValue(it).id)
            deleted++
        }

        saveSuccess(source, snapshot)
        return SyncResult(snapshot.commit, true, created, updated, deleted)
    }

    /**
     * The files decide the variables they define. What only exists in Yaade stays:
     * secrets, and variables that scripts created with env.set.
     */
    private fun mergeEnvs(oldData: JsonObject, newEnvs: JsonObject): JsonObject {
        val result = newEnvs.copy()
        val oldEnvs = oldData.getJsonObject("envs") ?: return result
        val fromFiles = oldData.getJsonObject(GIT_KEY)?.getJsonObject("envKeys")
        oldEnvs.forEach { (name, value) ->
            val oldEnv = value as? JsonObject ?: return@forEach
            val secrets = oldEnv.getJsonObject("secrets")
            val hasSecrets = secrets != null && !secrets.isEmpty
            val env = result.getJsonObject(name)
            if (env == null) {
                // Secrets cannot be recovered, so renaming an environment by mistake
                // must not destroy them.
                if (hasSecrets) result.put(name, oldEnv.copy())
                return@forEach
            }
            if (hasSecrets) env.put("secrets", secrets!!.copy())
            // On the first sync of an existing collection nothing came from files yet,
            // so every variable counts as Yaade's own and is kept.
            val previous = fromFiles?.getJsonArray(name)?.map { it as String } ?: listOf()
            val data = env.getJsonObject("data")
            oldEnv.getJsonObject("data")?.forEach { (key, v) ->
                if (!data.containsKey(key) && key !in previous) data.put(key, v)
            }
        }
        return result
    }

    private fun saveSuccess(source: GitSourceDb, snapshot: GitSnapshot) {
        source.lastCommit = snapshot.commit
        source.contentHash = hash(snapshot)
        source.lastSyncAt = System.currentTimeMillis()
        source.lastError = ""
        daoManager.gitSourceDao.update(source)
    }

    private fun hash(snapshot: GitSnapshot): String {
        val digest = MessageDigest.getInstance("SHA-256")
        snapshot.files.toSortedMap().forEach { (path, content) ->
            digest.update("$path\u0000${content.size}\u0000".toByteArray())
            digest.update(content)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** One transaction, while no script is running. */
    private fun <T> transaction(block: () -> T): T {
        try {
            return runGate.sync(MAX_WAIT_MS) {
                TransactionManager.callInTransaction(daoManager.connectionSource) { block() }
            }
        } catch (e: TimeoutException) {
            throw GitException("Scripts are still running, so nothing was changed. Try again")
        } catch (e: java.sql.SQLException) {
            // ormlite wraps whatever the block throws
            throw when (val cause = e.cause) {
                is GitException, is CollectionFilesException -> cause
                else -> e
            }
        }
    }

    // sent after the commit, so the cron runner never sees a rolled back script
    private inner class Events {

        val saved = mutableListOf<JobScriptDb>()
        val deleted = mutableListOf<Long>()

        fun send() {
            saved.forEach(onScriptSaved)
            deleted.forEach(onScriptDeleted)
        }
    }

    companion object {

        // longer than any run can take
        private val MAX_WAIT_MS = SCRIPT_RUNNER_TIMEOUT * 2 + 10_000
    }
}
