package com.espero.yaade

import java.util.Properties

/**
 * The product version, read once from the version.properties resource. That file
 * is the single source of truth and documents the numbering; it is
 * edited by hand, never generated.
 *
 * Falls back to "dev" when the resource cannot be read, which is what a run
 * against loose classes (i.e. without Gradle's processResources step) will show.
 * The fallback keeps a missing resource from taking the whole server down over a
 * cosmetic string.
 */
val VERSION: String = readVersion()

/** Only here to give [readVersion] a class whose loader can see the resource. */
private object VersionResource

private fun readVersion(): String {
    val version = runCatching {
        VersionResource.javaClass.getResourceAsStream("/version.properties")?.use { stream ->
            Properties().apply { load(stream) }.getProperty("version")
        }
    }.getOrNull()
    return version?.trim()?.takeIf(String::isNotEmpty) ?: "dev"
}
