package com.espero.yaade.services.git

import com.cronutils.model.CronType
import com.cronutils.model.definition.CronDefinitionBuilder
import com.cronutils.parser.CronParser
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject

class CollectionFilesException(message: String) : RuntimeException(message)

/** Paths are relative to the synced folder and use '/'. The root collection is "". */
class CollectionFile(val path: String, val data: JsonObject)

/** [path] is the file path without its suffix, e.g. "auth/login". */
class RequestFile(val path: String, val type: String, val data: JsonObject)
class ScriptFile(val path: String, val data: JsonObject)

/** Collections are ordered parents first. */
class CollectionTree(
    val collections: List<CollectionFile>,
    val requests: List<RequestFile>,
    val scripts: List<ScriptFile>
)

/**
 * The file format of a collection that lives in a repository. A folder is a
 * collection, and it holds:
 *
 *   collection.json       name, description, headers, environments...
 *   <name>.request.json   one request
 *   <name>.script.js      the code of one job script
 *   <name>.script.json    optional: its name, description and schedule
 *
 * Unknown keys are errors: a typo that is silently ignored would look like Yaade
 * did not pick up a change. Documented in docs/docs/git-collections.md.
 */
object CollectionFiles {

    const val COLLECTION_FILE = "collection.json"
    const val REQUEST_SUFFIX = ".request.json"
    const val SCRIPT_SUFFIX = ".script.js"
    const val SCRIPT_META_SUFFIX = ".script.json"

    val COLLECTION_KEYS = listOf(
        "name", "description", "rank", "headers", "auth", "requestScript", "responseScript",
        "settings", "envs"
    )
    val ENV_KEYS = listOf("proxy", "parentEnvName", "data", "secretKeys")
    val REQUEST_KEYS = listOf(
        "name", "description", "rank", "method", "uri", "params", "headers", "auth",
        "contentType", "body", "formDataBody", "message", "requestScript", "responseScript"
    )
    val SCRIPT_KEYS = listOf(
        "name", "description", "rank", "cronExpression", "enabled", "selectedEnvName",
        "storeMaxResults"
    )
    private val STRING_KEYS = setOf(
        "name", "description", "requestScript", "responseScript", "method", "uri", "contentType",
        "message", "cronExpression", "selectedEnvName", "proxy", "parentEnvName"
    )
    private val ARRAY_KEYS = setOf("headers", "params", "formDataBody", "secretKeys")
    private val OBJECT_KEYS = setOf("auth", "settings", "envs", "data")
    private val INT_KEYS = setOf("rank", "storeMaxResults")

    private val cronParser =
        CronParser(CronDefinitionBuilder.instanceDefinitionFor(CronType.UNIX))

    fun accepts(path: String): Boolean {
        val name = path.substringAfterLast('/')
        return name == COLLECTION_FILE || name.endsWith(REQUEST_SUFFIX) ||
                name.endsWith(SCRIPT_SUFFIX) || name.endsWith(SCRIPT_META_SUFFIX)
    }

    fun parse(files: Map<String, ByteArray>): CollectionTree {
        if (COLLECTION_FILE !in files) {
            throw CollectionFilesException(
                "The folder has no $COLLECTION_FILE, so it is not a collection"
            )
        }
        // every folder on the way to a file is a collection
        val folders = sortedSetOf("")
        files.keys.forEach { path ->
            var folder = parentOf(path)
            while (folder.isNotEmpty()) {
                folders.add(folder)
                folder = parentOf(folder)
            }
        }
        val collections = folders.sortedWith(compareBy({ it.count { c -> c == '/' } }, { it }))
            .map { folder -> parseCollection(folder, files) }

        val requests = files.keys.filter { it.endsWith(REQUEST_SUFFIX) }.map { file ->
            val path = file.removeSuffix(REQUEST_SUFFIX)
            requireName(file, path)
            val json = readJson(file, files.getValue(file))
            val type = json.remove("type") ?: "REST"
            if (type != "REST" && type != "WS") {
                throw CollectionFilesException("$file: type must be REST or WS")
            }
            // a JSON body can be written as JSON instead of as an escaped string
            when (val body = json.getValue("body")) {
                is JsonObject -> json.put("body", body.encodePrettily())
                is JsonArray -> json.put("body", body.encodePrettily())
                null, is String -> {}
                else -> throw CollectionFilesException("$file: body must be a string or JSON")
            }
            checkKeys(file, json, REQUEST_KEYS)
            if (json.getString("name").isNullOrEmpty()) json.put("name", nameOf(path))
            if (type == "REST" && json.getString("method") == null) json.put("method", "GET")
            RequestFile(path, type as String, json)
        }

        files.keys.filter { it.endsWith(SCRIPT_META_SUFFIX) }.forEach {
            if (it.removeSuffix(SCRIPT_META_SUFFIX) + SCRIPT_SUFFIX !in files) {
                throw CollectionFilesException("$it: there is no matching $SCRIPT_SUFFIX file")
            }
        }
        val scripts = files.keys.filter { it.endsWith(SCRIPT_SUFFIX) }.map { file ->
            val path = file.removeSuffix(SCRIPT_SUFFIX)
            requireName(file, path)
            val metaFile = path + SCRIPT_META_SUFFIX
            val json = files[metaFile]?.let { readJson(metaFile, it) } ?: JsonObject()
            checkKeys(metaFile, json, SCRIPT_KEYS)
            if (json.getString("name").isNullOrEmpty()) json.put("name", nameOf(path))
            val cron = json.getString("cronExpression")
            if (!cron.isNullOrEmpty()) {
                try {
                    cronParser.parse(cron)
                } catch (e: Exception) {
                    throw CollectionFilesException("$metaFile: invalid cronExpression '$cron'")
                }
            }
            json.put("enabled", json.getValue("enabled") ?: false)
            json.put("script", files.getValue(file).decodeToString().removePrefix("\uFEFF"))
            ScriptFile(path, json)
        }
        return CollectionTree(
            withRanks(collections, { it.path }, { it.data }),
            withRanks(requests, { it.path }, { it.data }),
            withRanks(scripts, { it.path }, { it.data })
        )
    }

    private fun parseCollection(folder: String, files: Map<String, ByteArray>): CollectionFile {
        val file = if (folder.isEmpty()) COLLECTION_FILE else "$folder/$COLLECTION_FILE"
        val json = files[file]?.let { readJson(file, it) } ?: JsonObject()
        checkKeys(file, json, COLLECTION_KEYS)
        if (json.getString("name").isNullOrEmpty()) {
            if (folder.isEmpty()) throw CollectionFilesException("$file: name is missing")
            json.put("name", nameOf(folder))
        }
        val envs = json.getJsonObject("envs") ?: JsonObject()
        for (name in envs.fieldNames()) {
            val env = envs.getValue(name) as? JsonObject
                ?: throw CollectionFilesException("$file: environment '$name' must be an object")
            if (env.containsKey("secrets")) {
                throw CollectionFilesException(
                    "$file: environment '$name' has secrets. Secrets do not belong in git, " +
                            "set them in the collection's Environments tab"
                )
            }
            checkKeys("$file, environment '$name'", env, ENV_KEYS)
            val data = env.getJsonObject("data") ?: JsonObject()
            data.forEach { (key, value) ->
                if (value !is String) {
                    throw CollectionFilesException(
                        "$file, environment '$name': the value of '$key' must be a string"
                    )
                }
            }
            env.put("data", data)
            // NOTE: unlike the UI, whose default is the browser extension. A
            // collection in git is there to be run by the server.
            if (env.getString("proxy") == null) env.put("proxy", "server")
        }
        json.put("envs", envs)
        return CollectionFile(folder, json)
    }

    private fun readJson(file: String, content: ByteArray): JsonObject {
        try {
            // copy() because nested values are plain maps until they are wrapped
            return JsonObject(content.decodeToString().removePrefix("\uFEFF")).copy()
        } catch (e: Exception) {
            val reason = (e.cause?.message ?: e.message ?: "").lines().first()
            throw CollectionFilesException("$file: not a valid JSON object. $reason")
        }
    }

    private fun checkKeys(where: String, json: JsonObject, allowed: List<String>) {
        json.fieldNames().toList().forEach { key ->
            if (key !in allowed) {
                throw CollectionFilesException(
                    "$where: unknown key '$key'. Allowed: ${allowed.joinToString(", ")}"
                )
            }
            val value = json.getValue(key)
            if (value == null) {
                json.remove(key)
                return@forEach
            }
            val expected = when {
                key in STRING_KEYS && value !is String -> "a string"
                key in ARRAY_KEYS && value !is JsonArray -> "an array"
                key in OBJECT_KEYS && value !is JsonObject -> "an object"
                key in INT_KEYS && value !is Int -> "a whole number"
                key == "enabled" && value !is Boolean -> "true or false"
                else -> null
            }
            if (expected != null) {
                throw CollectionFilesException("$where: '$key' must be $expected")
            }
        }
        for (key in listOf("headers", "params", "formDataBody")) {
            json.getJsonArray(key)?.forEach {
                if (it !is JsonObject) {
                    throw CollectionFilesException(
                        "$where: every row of '$key' must be an object with key and value"
                    )
                }
            }
        }
    }

    private fun requireName(file: String, path: String) {
        if (nameOf(path).isEmpty()) throw CollectionFilesException("$file: the file has no name")
    }

    // An explicit rank wins, the rest follow in alphabetical order.
    private fun <T> withRanks(
        items: List<T>,
        path: (T) -> String,
        data: (T) -> JsonObject
    ): List<T> {
        items.groupBy { parentOf(path(it)) }.values.forEach { siblings ->
            siblings.sortedWith(
                compareBy({ data(it).getInteger("rank") ?: Int.MAX_VALUE }, { path(it) })
            ).forEachIndexed { index, item -> data(item).put("rank", index) }
        }
        return items
    }

    fun parentOf(path: String): String = path.substringBeforeLast('/', "")

    fun nameOf(path: String): String = path.substringAfterLast('/')

    /** A file name for an item, unique among [taken]. */
    fun fileName(name: String, taken: MutableSet<String>): String {
        val base = name.trim().lowercase()
            .replace(Regex("[^\\p{L}\\p{N}._-]+"), "-")
            .trim('-', '.').take(80).ifEmpty { "unnamed" }
        var candidate = base
        var i = 2
        while (!taken.add(candidate)) candidate = "$base-${i++}"
        return candidate
    }

    /** Resolves the path given to exec() in a script that lives in [folder]. */
    fun resolve(folder: String, path: String): String? {
        val segments = ArrayDeque<String>()
        if (!path.startsWith("/")) {
            segments.addAll(folder.split('/').filter { it.isNotEmpty() })
        }
        for (segment in path.removeSuffix(REQUEST_SUFFIX).split('/')) {
            when (segment) {
                "", "." -> {}
                ".." -> segments.removeLastOrNull() ?: return null
                else -> segments.addLast(segment)
            }
        }
        return segments.joinToString("/")
    }
}
