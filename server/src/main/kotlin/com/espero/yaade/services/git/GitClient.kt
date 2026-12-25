package com.espero.yaade.services.git

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class GitException(message: String) : RuntimeException(message)

data class GitLocation(
    val url: String,
    val branch: String,
    val path: String,
    val username: String,
    val token: String
)

/** [files] is keyed by the path relative to the requested folder. */
class GitSnapshot(val commit: String, val files: Map<String, ByteArray>)

interface GitFetcher {

    fun fetch(location: GitLocation, accept: (path: String) -> Boolean): GitSnapshot
}

/**
 * Reads one folder of a remote repository with the git command line.
 *
 * Only the tip commit is fetched, without file contents (a blobless partial
 * fetch), and then only the contents of the files we want - so the repository can
 * be large. Files are read out of the object database and never checked out, so
 * nothing in a repository (symlinks, hooks, .gitattributes filters) can touch the
 * server's file system.
 */
class GitClient(
    private val timeoutSeconds: Long = 60,
    private val maxFiles: Int = 5_000,
    private val maxBytes: Int = 32 * 1024 * 1024
) : GitFetcher {

    override fun fetch(location: GitLocation, accept: (path: String) -> Boolean): GitSnapshot {
        validateUrl(location.url)
        validateBranch(location.branch)
        val folder = normalizePath(location.path)
        val dir = Files.createTempDirectory("git-source").toFile()
        try {
            return fetchInto(dir, location, folder, accept)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun fetchInto(
        dir: File,
        location: GitLocation,
        folder: String,
        accept: (path: String) -> Boolean
    ): GitSnapshot {
        git(dir, location, listOf("init", "--quiet", "--bare", "."))
        git(dir, location, listOf("remote", "add", "origin", location.url))
        git(
            dir, location, listOf(
                "fetch", "--quiet", "--depth=1", "--no-tags", "--filter=blob:none",
                "origin", "+refs/heads/${location.branch}:refs/heads/tip"
            )
        )
        val commit = git(dir, location, listOf("rev-parse", "refs/heads/tip"))
            .decodeToString().trim()

        // NOTE: the whole tree is listed and filtered here instead of passing the
        // folder to git, so its name never has to survive an argument encoding.
        val prefix = if (folder.isEmpty()) "" else "$folder/"
        val blobs = LinkedHashMap<String, String>()
        var folderExists = folder.isEmpty()
        git(dir, location, listOf("ls-tree", "-r", "-z", "refs/heads/tip"))
            .decodeToString().split('\u0000').filter { it.isNotEmpty() }.forEach { line ->
                val (meta, path) = line.split('\t', limit = 2)
                if (!path.startsWith(prefix)) return@forEach
                folderExists = true
                val (mode, type, oid) = meta.split(' ')
                val relative = path.removePrefix(prefix)
                // 120000 is a symlink. Its content is a path, not a file of ours.
                if (type == "blob" && mode != "120000" && accept(relative)) {
                    blobs[relative] = oid
                }
            }
        if (!folderExists) {
            throw GitException("Folder '$folder' does not exist on branch '${location.branch}'")
        }
        if (blobs.size > maxFiles) {
            throw GitException("Too many files: ${blobs.size}, the limit is $maxFiles")
        }
        if (blobs.isEmpty()) return GitSnapshot(commit, emptyMap())

        val oids = blobs.values.distinct()
        val stdin = oids.joinToString("\n", postfix = "\n").toByteArray()
        try {
            git(
                dir, location, listOf(
                    "-c", "fetch.negotiationAlgorithm=noop", "fetch", "--quiet", "--no-tags",
                    "--no-write-fetch-head", "--filter=blob:none", "--stdin", "origin"
                ), stdin
            )
        } catch (e: GitException) {
            // Only an optimization: a server that refuses to serve objects by id is
            // handled by cat-file, which fetches what is missing one by one.
        }
        val contents = parseBatch(git(dir, location, listOf("cat-file", "--batch"), stdin))
        return GitSnapshot(commit, blobs.mapValues { (path, oid) ->
            contents[oid] ?: throw GitException("Could not read file '$path'")
        })
    }

    // Format per object: "<oid> <type> <size>\n<content>\n"
    private fun parseBatch(out: ByteArray): Map<String, ByteArray> {
        val result = HashMap<String, ByteArray>()
        var pos = 0
        while (pos < out.size) {
            var end = pos
            while (out[end] != '\n'.code.toByte()) end++
            val header = out.decodeToString(pos, end).split(' ')
            pos = end + 1
            if (header.size != 3) continue // "<oid> missing"
            val size = header[2].toInt()
            result[header[0]] = out.copyOfRange(pos, pos + size)
            pos += size + 1
        }
        return result
    }

    private fun git(
        dir: File,
        location: GitLocation,
        args: List<String>,
        stdin: ByteArray = ByteArray(0)
    ): ByteArray {
        // The credentials are only passed in the environment, where other users of
        // the machine cannot see them, and never on the command line.
        val command = listOf(
            "git",
            "-c", "credential.helper=",
            "-c", "credential.helper=$CREDENTIAL_HELPER",
            // a redirect could carry the credentials to another host
            "-c", "http.followRedirects=false",
            "-c", "gc.auto=0",
            "-c", "maintenance.auto=false"
        ) + args
        val builder = ProcessBuilder(command).directory(dir)
        builder.environment().apply {
            keys.removeIf { it.startsWith("GIT_") }
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_CONFIG_GLOBAL", File(dir, "no-global-config").path)
            put("GIT_TERMINAL_PROMPT", "0")
            put("GIT_ALLOW_PROTOCOL", "http:https")
            put("LC_ALL", "C")
            put("YAADE_GIT_USERNAME", location.username.ifEmpty { DEFAULT_USERNAME })
            put("YAADE_GIT_TOKEN", location.token)
        }
        val process = try {
            builder.start()
        } catch (e: java.io.IOException) {
            throw GitException("The git command is not installed on the server")
        }
        try {
            val stdout = CompletableFuture.supplyAsync { readLimited(process.inputStream) }
            val stderr = CompletableFuture.supplyAsync { readLimited(process.errorStream) }
            CompletableFuture.runAsync {
                try {
                    process.outputStream.use { it.write(stdin) }
                } catch (_: java.io.IOException) {
                    // git exited early, its exit code tells why
                }
            }
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                throw GitException("git timed out after $timeoutSeconds seconds")
            }
            val out = stdout.get(5, TimeUnit.SECONDS)
            val err = stderr.get(5, TimeUnit.SECONDS)?.decodeToString() ?: ""
            if (process.exitValue() != 0) {
                throw GitException(explain(err, location))
            }
            return out ?: throw GitException(
                "The folder is too large, the limit is ${maxBytes / 1024 / 1024} MB"
            )
        } finally {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
        }
    }

    // null when there is more than the limit. Keeps draining, so git does not block.
    private fun readLimited(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var tooLarge = false
        input.use {
            while (true) {
                val n = it.read(buffer)
                if (n == -1) break
                if (out.size() + n > maxBytes) tooLarge = true else out.write(buffer, 0, n)
            }
        }
        return if (tooLarge) null else out.toByteArray()
    }

    private fun explain(stderr: String, location: GitLocation): String {
        val text = if (location.token.isEmpty()) stderr else stderr.replace(location.token, "***")
        return when {
            "Authentication failed" in text || "could not read Username" in text ||
                    "could not read Password" in text || "403" in text ->
                "The repository refused the credentials. Check the user name and the token, " +
                        "and that the token may read the repository"

            "couldn't find remote ref" in text ->
                "Branch '${location.branch}' does not exist"

            "unable to update url base from redirection" in text || "error: 30" in text ->
                "The repository address redirects. Use the exact clone address, " +
                        "which usually ends with .git"

            else -> {
                val line = text.lines().firstOrNull { it.startsWith("fatal:") }
                    ?: text.lines().firstOrNull { it.isNotBlank() }
                    ?: "unknown error"
                "git failed: ${line.removePrefix("fatal:").trim()}"
            }
        }
    }

    companion object {

        // GitLab accepts any user name with a personal or project token. A deploy
        // token needs its own.
        const val DEFAULT_USERNAME = "oauth2"

        private const val CREDENTIAL_HELPER =
            "!f() { test \"\$1\" = get || exit 0; test -n \"\$YAADE_GIT_TOKEN\" || exit 0; " +
                    "printf 'username=%s\\npassword=%s\\n' " +
                    "\"\$YAADE_GIT_USERNAME\" \"\$YAADE_GIT_TOKEN\"; }; f"

        private val BRANCH = Regex("[A-Za-z0-9_][A-Za-z0-9._/+#-]*")

        fun validateUrl(url: String) {
            val uri = try {
                URI(url)
            } catch (e: Exception) {
                throw GitException("The repository address is not a valid URL")
            }
            if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrEmpty()) {
                throw GitException("The repository address must start with http:// or https://")
            }
            if (uri.userInfo != null) {
                throw GitException(
                    "Do not put credentials in the repository address, use the token field"
                )
            }
            if (url.any { it.code !in 33..126 } || uri.query != null || uri.fragment != null) {
                throw GitException("The repository address is not a valid clone address")
            }
        }

        fun validateBranch(branch: String) {
            if (!BRANCH.matches(branch) || ".." in branch || "//" in branch ||
                branch.endsWith("/") || branch.endsWith(".") || branch.endsWith(".lock")
            ) {
                throw GitException("Invalid branch name: '$branch'")
            }
        }

        fun normalizePath(path: String): String {
            val segments = path.replace('\\', '/').split('/')
                .filter { it.isNotEmpty() && it != "." }
            if (".." in segments) throw GitException("The folder must not contain '..'")
            return segments.joinToString("/")
        }
    }
}
