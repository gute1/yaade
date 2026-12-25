package com.espero.yaade.services.git

import com.espero.yaade.db.DaoManager
import com.espero.yaade.model.db.CollectionDb
import com.espero.yaade.model.db.JobScriptDb
import com.espero.yaade.model.db.RequestDb
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject

/** The rows of a collection and everything below it, by the path of their file. */
class CollectionRows(
    val collections: LinkedHashMap<String, CollectionDb>,
    val requests: LinkedHashMap<String, RequestDb>,
    val scripts: LinkedHashMap<String, JobScriptDb>
)

/**
 * Writes an existing collection as files.
 *
 * [paths] is also what connects an existing collection to the files that were
 * exported from it, so it has to give the same answer both times: it only depends
 * on names and ids.
 */
class CollectionExporter(private val daoManager: DaoManager) {

    fun paths(root: CollectionDb): CollectionRows {
        val all = daoManager.collectionDao.getAll()
        val rows = CollectionRows(LinkedHashMap(), LinkedHashMap(), LinkedHashMap())
        fun visit(collection: CollectionDb, path: String, visited: Set<Long>) {
            rows.collections[path] = collection
            val prefix = if (path.isEmpty()) "" else "$path/"
            val requestNames = mutableSetOf<String>()
            daoManager.requestDao.getAllInCollection(collection.id).sortedBy { it.id }.forEach {
                val name = it.jsonData().getString("name") ?: ""
                rows.requests[prefix + CollectionFiles.fileName(name, requestNames)] = it
            }
            val scriptNames = mutableSetOf<String>()
            daoManager.jobScriptDao.getAllInCollection(collection.id).sortedBy { it.id }.forEach {
                val name = it.jsonData().getString("name") ?: ""
                rows.scripts[prefix + CollectionFiles.fileName(name, scriptNames)] = it
            }
            val folderNames = mutableSetOf<String>()
            all.filter { it.jsonData().getLong("parentId") == collection.id }
                .filter { it.id !in visited }.sortedBy { it.id }.forEach {
                    val name = it.jsonData().getString("name") ?: ""
                    visit(
                        it, prefix + CollectionFiles.fileName(name, folderNames), visited + it.id
                    )
                }
        }
        visit(root, "", setOf(root.id))
        return rows
    }

    /** File contents by path. Things a person has to look at are in EXPORT-NOTES.md. */
    fun export(root: CollectionDb): Map<String, String> {
        val rows = paths(root)
        val files = LinkedHashMap<String, String>()
        val notes = mutableListOf<String>()

        for ((path, collection) in rows.collections) {
            val data = collection.jsonData()
            val file = if (path.isEmpty()) CollectionFiles.COLLECTION_FILE
            else "$path/${CollectionFiles.COLLECTION_FILE}"
            val out = pick(data, CollectionFiles.COLLECTION_KEYS - "envs")
            if (path.isEmpty()) out.remove("rank")
            removeCredentials(file, out, notes)
            val envs = JsonObject()
            data.getJsonObject("envs")?.forEach { (name, value) ->
                val env = value as? JsonObject ?: return@forEach
                val outEnv = pick(env, CollectionFiles.ENV_KEYS - "secretKeys")
                val secretKeys = env.getJsonObject("secrets")?.fieldNames()?.sorted() ?: listOf()
                if (secretKeys.isNotEmpty()) {
                    outEnv.put("secretKeys", JsonArray(secretKeys))
                    notes.add(
                        "$file: environment '$name' uses the secrets ${secretKeys.joinToString()}. " +
                                "Their values were not exported."
                    )
                }
                val variables = JsonObject()
                outEnv.getJsonObject("data")?.forEach { (key, v) ->
                    if (v != null) variables.put(key, v.toString())
                    if (looksSecret(key) && isLiteral(v)) {
                        notes.add(
                            "$file: environment '$name' has the plain variable '$key', which " +
                                    "looks like a credential. Its value WAS exported. Make it a " +
                                    "secret before you commit this file."
                        )
                    }
                }
                outEnv.put("data", variables)
                envs.put(name, outEnv)
            }
            if (!envs.isEmpty) out.put("envs", envs)
            files[file] = out.encodePrettily() + "\n"
        }
        for ((path, request) in rows.requests) {
            val file = path + CollectionFiles.REQUEST_SUFFIX
            val out = JsonObject().put("type", request.type)
                .mergeIn(pick(request.jsonData(), CollectionFiles.REQUEST_KEYS))
            removeCredentials(file, out, notes)
            files[file] = out.encodePrettily() + "\n"
        }
        for ((path, script) in rows.scripts) {
            val data = script.jsonData()
            val code = data.getString("script") ?: ""
            files[path + CollectionFiles.SCRIPT_SUFFIX] = code
            files[path + CollectionFiles.SCRIPT_META_SUFFIX] =
                pick(data, CollectionFiles.SCRIPT_KEYS).encodePrettily() + "\n"
            if (Regex("\\bexec\\s*\\(").containsMatchIn(code)) {
                notes.add(
                    "$path${CollectionFiles.SCRIPT_SUFFIX}: calls exec(). Request ids keep working " +
                            "if you connect this same collection to the repository. A new " +
                            "collection gets new ids, so use paths there: exec(\"/folder/name\", ...)."
                )
            }
        }
        if (notes.isNotEmpty()) {
            files["EXPORT-NOTES.md"] =
                "# Read before you commit\n\n" + notes.joinToString("\n") { "- $it" } + "\n"
        }
        return files
    }

    private fun pick(data: JsonObject, keys: List<String>): JsonObject {
        val result = JsonObject()
        for (key in keys) {
            val value = data.getValue(key) ?: continue
            if (value == "" || (value is JsonArray && value.isEmpty)) continue
            result.put(key, value)
        }
        return result
    }

    private fun removeCredentials(file: String, data: JsonObject, notes: MutableList<String>) {
        data.getJsonObject("auth")?.let { original ->
            val auth = original.copy()
            val removed = mutableListOf<String>()
            for (type in listOf("basic", "oauth2")) {
                val config = auth.getJsonObject(type) ?: continue
                // tokens are the result of a login, never configuration
                config.remove("accessToken")
                config.remove("refreshToken")
                for (key in listOf("password", "clientSecret")) {
                    if (isLiteral(config.getValue(key))) {
                        config.remove(key)
                        removed.add("$type $key")
                    }
                }
            }
            data.put("auth", auth)
            if (removed.isNotEmpty()) {
                notes.add(
                    "$file: the ${removed.joinToString()} was removed. Store it as an " +
                            "environment secret and refer to it as \$S{name}."
                )
            }
        }
        for (rows in listOf("headers", "params", "formDataBody")) {
            data.getJsonArray(rows)?.forEach {
                val row = it as? JsonObject ?: return@forEach
                val key = row.getString("key") ?: return@forEach
                if (looksSecret(key) && isLiteral(row.getValue("value"))) {
                    notes.add(
                        "$file: '$key' in $rows looks like a credential. Its value WAS " +
                                "exported. Move it to an environment secret before you commit."
                    )
                }
            }
        }
    }

    private fun looksSecret(key: String) = SECRET_NAME.containsMatchIn(key)

    private fun isLiteral(value: Any?) =
        value is String && value.isNotEmpty() && "\${" !in value && "\$S{" !in value

    companion object {

        private val SECRET_NAME =
            Regex("passw|secret|token|api[-_]?key|authorization|credential", RegexOption.IGNORE_CASE)
    }
}
