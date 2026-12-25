package com.espero.yaade.services.git

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

fun files(vararg entries: Pair<String, String>): Map<String, ByteArray> =
    entries.associate { it.first to it.second.toByteArray() }

class CollectionFilesTest {

    private fun error(vararg entries: Pair<String, String>): String =
        assertThrows(CollectionFilesException::class.java) {
            CollectionFiles.parse(files(*entries))
        }.message!!

    @Test
    fun `reads folders, requests and scripts`() {
        val tree = CollectionFiles.parse(
            files(
                "collection.json" to """{"name":"API","envs":{"dev":{"data":{"baseUrl":"http://x"}}}}""",
                "ping.request.json" to """{"uri":"${'$'}{baseUrl}/ping"}""",
                "auth/sub/login.request.json" to """{"name":"Log in","method":"POST","body":{"a":[1]}}""",
                "ci.script.js" to "log('hi')",
                "ci.script.json" to """{"name":"CI: all","cronExpression":"0 5 * * *","enabled":true}"""
            )
        )
        assertEquals(listOf("", "auth", "auth/sub"), tree.collections.map { it.path })
        assertEquals("auth", tree.collections[1].data.getString("name"))
        val env = tree.collections[0].data.getJsonObject("envs").getJsonObject("dev")
        assertEquals("server", env.getString("proxy"))
        val ping = tree.requests.first { it.path == "ping" }
        assertEquals("GET", ping.data.getString("method"))
        assertEquals("ping", ping.data.getString("name"))
        val login = tree.requests.first { it.path == "auth/sub/login" }
        assertTrue(login.data.getString("body").contains("\"a\""))
        assertEquals("log('hi')", tree.scripts.single().data.getString("script"))
        assertEquals("CI: all", tree.scripts.single().data.getString("name"))
        assertEquals(true, tree.scripts.single().data.getBoolean("enabled"))
    }

    @Test
    fun `explicit ranks come first and the rest is alphabetical`() {
        val root = "collection.json" to """{"name":"x"}"""
        val tree = CollectionFiles.parse(
            files(
                root, "b.request.json" to "{}", "a.request.json" to "{}",
                "z.request.json" to """{"rank":0}"""
            )
        )
        assertEquals(
            listOf("z", "a", "b"),
            tree.requests.sortedBy { it.data.getInteger("rank") }.map { it.path }
        )
    }

    @Test
    fun `says which file is wrong and why`() {
        val root = "collection.json" to """{"name":"x"}"""
        assertTrue("no collection.json" in error("a.request.json" to "{}"))
        assertTrue("a.request.json: not a valid JSON" in error(root, "a.request.json" to "{"))
        assertTrue("unknown key 'url'" in error(root, "a.request.json" to """{"url":"x"}"""))
        assertTrue("'uri' must be a string" in error(root, "a.request.json" to """{"uri":1}"""))
        assertTrue("type must be" in error(root, "a.request.json" to """{"type":5}"""))
        assertTrue("name is missing" in error("collection.json" to "{}"))
        assertTrue("no matching" in error(root, "a.script.json" to "{}"))
        assertTrue(
            "invalid cronExpression" in
                    error(root, "a.script.js" to "", "a.script.json" to """{"cronExpression":"x"}""")
        )
        assertTrue(
            "Secrets do not belong in git" in
                    error("collection.json" to """{"name":"x","envs":{"d":{"secrets":{"k":"v"}}}}""")
        )
        assertTrue(
            "must be a string" in
                    error("collection.json" to """{"name":"x","envs":{"d":{"data":{"k":1}}}}""")
        )
    }

    @Test
    fun `resolves exec paths`() {
        assertEquals("auth/login", CollectionFiles.resolve("auth", "login"))
        assertEquals("login", CollectionFiles.resolve("auth", "../login"))
        assertEquals("users/list", CollectionFiles.resolve("auth", "/users/list.request.json"))
        assertEquals("a", CollectionFiles.resolve("", "./a"))
        assertNull(CollectionFiles.resolve("", "../a"))
    }

    @Test
    fun `file names are safe and unique`() {
        val taken = mutableSetOf<String>()
        assertEquals("ci-enrollment-flow", CollectionFiles.fileName("CI: enrollment flow", taken))
        assertEquals("ci-enrollment-flow-2", CollectionFiles.fileName("CI/enrollment flow", taken))
        assertEquals("בדיקת-כניסה", CollectionFiles.fileName("בדיקת כניסה", taken))
        assertEquals("etc", CollectionFiles.fileName("../etc", taken))
        assertEquals("unnamed", CollectionFiles.fileName("", taken))
    }

    @Test
    fun `rejects addresses and branches that could reach something else`() {
        listOf(
            "file:///etc", "ssh://git@h/x", "ext::sh -c id", "/tmp/x", "http://u:p@h/x.git",
            "http://h/x.git?a=b", "-oops"
        ).forEach {
            assertThrows(GitException::class.java, { GitClient.validateUrl(it) }, it)
        }
        GitClient.validateUrl("http://192.168.1.10/group/project.git")
        listOf("-x", "a..b", "a b", "", "a:b", "x.lock", "a/").forEach {
            assertThrows(GitException::class.java, { GitClient.validateBranch(it) }, it)
        }
        GitClient.validateBranch("feature/x-1.2")
        assertThrows(GitException::class.java) { GitClient.normalizePath("a/../../b") }
        assertEquals("a/b", GitClient.normalizePath("/a//b/"))
    }
}
