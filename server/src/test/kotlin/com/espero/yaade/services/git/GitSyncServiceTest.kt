package com.espero.yaade.services.git

import com.espero.yaade.db.DaoManager
import com.espero.yaade.model.db.*
import com.espero.yaade.services.RunGate
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.*

class GitSyncServiceTest {

    private lateinit var dao: DaoManager
    private lateinit var service: GitSyncService
    private var repo = mapOf<String, ByteArray>()
    private var commit = 0
    private val saved = mutableListOf<JobScriptDb>()
    private val deleted = mutableListOf<Long>()

    private val base = arrayOf(
        "collection.json" to
                """{"name":"API","envs":{"dev":{"data":{"baseUrl":"http://a","old":"1"},"secretKeys":["key"]}}}""",
        "ping.request.json" to """{"uri":"/ping"}""",
        "auth/login.request.json" to """{"method":"POST"}""",
        "ci.script.js" to "one"
    )

    @BeforeEach
    fun setUp() {
        dao = DaoManager()
        dao.init("jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1", "sa", "")
        service = GitSyncService(dao, object : GitFetcher {
            override fun fetch(location: GitLocation, accept: (path: String) -> Boolean) =
                GitSnapshot("c${++commit}", repo.filterKeys(accept))
        }, RunGate(), { saved.add(it) }, { deleted.add(it) })
        push(*base)
    }

    @AfterEach
    fun tearDown() = dao.close()

    private fun push(vararg entries: Pair<String, String>) {
        repo = files(*entries)
    }

    private fun source() = GitSourceDb().apply {
        url = "http://h/x.git"
        branch = "main"
        ownerId = 7
    }

    private fun connect(existing: CollectionDb? = null): GitSourceDb =
        source().also { service.connect(it, existing, listOf("team"), null) }

    private fun collection(path: String) =
        dao.collectionDao.getAll().single { it.gitInfo()?.getString("path") == path }

    private fun requests() = dao.collectionDao.getAll()
        .flatMap { dao.requestDao.getAllInCollection(it.id) }
        .associateBy { it.jsonData().getString(GIT_PATH_KEY) }

    private fun script() = dao.jobScriptDao.getAll().single()

    @Test
    fun `connects a new collection`() {
        connect()
        assertEquals(setOf("ping", "auth/login"), requests().keys)
        assertEquals(setOf("team"), collection("auth").groups())
        assertEquals(collection("").id, collection("auth").jsonData().getLong("parentId"))
        assertEquals(7, script().ownerId)
        assertEquals(1, saved.size)
    }

    @Test
    fun `an update keeps ids, secrets, results and script variables`() {
        val source = connect()
        val ids = requests().mapValues { it.value.id }
        val scriptId = script().id
        val root = collection("")
        root.setSecret("dev", "key", "s3cret")
        root.setEnvVar("dev", "createdByScript", "x")
        root.setEnvVar("dev", "baseUrl", "changed by script")
        dao.collectionDao.update(root)
        script().let {
            it.patchData(JsonObject().put("results", JsonArray().add(JsonObject().put("success", true))))
            dao.jobScriptDao.update(it)
        }

        push(
            "collection.json" to """{"name":"API 2","envs":{"dev":{"data":{"baseUrl":"http://b"}}}}""",
            "ping.request.json" to """{"uri":"/ping2"}""",
            "auth/login.request.json" to """{"method":"POST"}""",
            "new.request.json" to "{}",
            "ci.script.js" to "two"
        )
        val result = service.sync(source.id, false)

        assertEquals(SyncResult("c2", true, created = 1, updated = 3, deleted = 0), result)
        assertEquals(ids, requests().filterKeys { it != "new" }.mapValues { it.value.id })
        assertEquals("/ping2", requests()["ping"]!!.jsonData().getString("uri"))
        assertEquals(scriptId, script().id)
        assertEquals("two", script().jsonData().getString("script"))
        assertEquals(1, script().jsonData().getJsonArray("results").size())
        val env = collection("").getEnv("dev")!!
        assertEquals("s3cret", env.getJsonObject("secrets").getString("key"))
        assertEquals(
            mapOf("baseUrl" to "http://b", "createdByScript" to "x"),
            env.getJsonObject("data").map
        )
    }

    @Test
    fun `removes what was removed, but never secrets`() {
        val source = connect()
        collection("").let { it.setSecret("dev", "key", "s"); dao.collectionDao.update(it) }
        val scriptId = script().id
        push("collection.json" to """{"name":"API"}""", "ping.request.json" to """{"uri":"/ping"}""")
        assertEquals(3, service.sync(source.id, false).deleted)
        assertEquals(setOf("ping"), requests().keys)
        assertEquals(1, dao.collectionDao.getAll().size)
        assertEquals(listOf(scriptId), deleted)
        assertEquals("s", collection("").getSecrets("dev")!!.getString("key"))
    }

    @Test
    fun `a broken push changes nothing and is reported`() {
        val source = connect()
        push(*base, "bad.request.json" to "{", "new.request.json" to "{}")
        assertThrows(CollectionFilesException::class.java) { service.sync(source.id, false) }
        assertEquals(setOf("ping", "auth/login"), requests().keys)
        assertTrue("bad.request.json" in dao.gitSourceDao.getById(source.id)!!.lastError)
        push(*base)
        service.sync(source.id, false)
        assertEquals("", dao.gitSourceDao.getById(source.id)!!.lastError)
    }

    @Test
    fun `a push that does not touch the files is skipped unless forced`() {
        val source = connect()
        assertFalse(service.sync(source.id, false).changed)
        assertEquals("c2", dao.gitSourceDao.getById(source.id)!!.lastCommit)
        collection("").let { it.setEnvVar("dev", "baseUrl", "x"); dao.collectionDao.update(it) }
        assertTrue(service.sync(source.id, true).changed)
        assertEquals("http://a", collection("").getEnvVar("dev", "baseUrl"))
    }

    @Test
    fun `an exported collection can be connected to its own files without losing ids`() {
        val root = CollectionDb(
            JsonObject().put("name", "Mine").put("rank", 4).put("groups", JsonArray().add("g")), 1
        )
        root.createEnv("dev", JsonObject().put("data", JsonObject().put("a", "1")))
        root.setSecret("dev", "key", "TOPSECRET")
        dao.collectionDao.create(root)
        val child = CollectionDb(JsonObject().put("name", "Sub").put("parentId", root.id), 1)
        dao.collectionDao.create(child)
        val request = RequestDb(
            child.id, "REST", JsonObject().put("name", "Log in").put("uri", "/x").put(
                "auth", JsonObject().put(
                    "basic", JsonObject().put("username", "u").put("password", "HUNTER2")
                )
            )
        )
        dao.requestDao.create(request)
        val script = JobScriptDb(
            root.id, 3, JsonObject().put("name", "CI: x").put("script", "exec(${request.id})")
        )
        dao.jobScriptDao.create(script)

        val exported = CollectionExporter(dao).export(root)
        val all = exported.values.joinToString()
        assertFalse("TOPSECRET" in all)
        assertFalse("HUNTER2" in all)
        assertTrue("exec()" in exported.getValue("EXPORT-NOTES.md"))
        repo = exported.mapValues { it.value.toByteArray() }

        connect(dao.collectionDao.getById(root.id))
        assertEquals(root.id, collection("").id)
        assertEquals(4, collection("").jsonData().getInteger("rank"))
        assertEquals(setOf("g"), collection("").groups())
        assertEquals("TOPSECRET", collection("").getSecrets("dev")!!.getString("key"))
        assertEquals(child.id, collection("sub").id)
        assertEquals(request.id, requests().getValue("sub/log-in").id)
        assertEquals(script.id, script().id)
        assertEquals(3, script().ownerId)
    }

    @Test
    fun `refuses to connect a collection that has more than the folder`() {
        val root = CollectionDb(JsonObject().put("name", "Mine"), 1)
        dao.collectionDao.create(root)
        dao.requestDao.create(RequestDb(root.id, "REST", JsonObject().put("name", "precious")))
        val e = assertThrows(CollectionFilesException::class.java) { connect(root) }
        assertTrue("precious.request.json" in e.message!!)
        assertEquals(1, dao.requestDao.getAllInCollection(root.id).size)
        assertFalse(dao.collectionDao.getById(root.id)!!.isFromGit())
        assertNull(dao.gitSourceDao.getByCollectionId(root.id), "rolled back")
    }

    @Test
    fun `disconnecting leaves a regular collection`() {
        val source = connect()
        assertEquals(1, service.missingSecrets(source).size())
        val e = assertThrows(com.espero.yaade.server.errors.ServerError::class.java) {
            assertEditable(collection(""))
        }
        assertEquals(409, e.code)
        service.disconnect(source)
        assertTrue(dao.collectionDao.getAll().none { it.isFromGit() })
        assertEquals(2, dao.collectionDao.getAll().size)
        assertNull(dao.gitSourceDao.getById(source.id))
    }

    @Test
    fun `finds requests by path only inside the same source`() {
        connect()
        val login = requests().getValue("auth/login").id
        assertEquals(login, dao.findRequestByGitPath(collection("").id, "auth/login"))
        assertEquals(login, dao.findRequestByGitPath(collection("auth").id, "login"))
        assertThrows(IllegalArgumentException::class.java) {
            dao.findRequestByGitPath(collection("").id, "nope")
        }
    }
}
