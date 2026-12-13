package org.openrndr.internal.vulkan

import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

private val logger = KotlinLogging.logger { }

/**
 * Where the Vulkan driver keeps what it made in earlier runs: the SPIR-V of shaders and the data of its pipeline cache.
 *
 * It is the `openrndr/vulkan` folder of the user's caches: `~/Library/Caches` on macOS, `%LOCALAPPDATA%` on Windows and
 * `$XDG_CACHE_HOME` or `~/.cache` elsewhere. `-Dorg.openrndr.vulkan.cache=false` turns caching off,
 * `-Dorg.openrndr.vulkan.cache=<folder>` keeps it in another folder.
 */
object CacheVulkan {
    /** the folder of the cache, null when caching is off; drivers made after it is changed use the new one */
    var directory: File? = run {
        val property = System.getProperty("org.openrndr.vulkan.cache")
        when {
            property == "false" -> null
            !property.isNullOrBlank() && property != "true" -> File(property)
            else -> defaultDirectory()?.resolve("openrndr/vulkan")
        }
    }

    private fun defaultDirectory(): File? {
        val home = System.getProperty("user.home")?.let(::File)
        val os = System.getProperty("os.name").lowercase()
        return when {
            "mac" in os -> home?.resolve("Library/Caches")
            "windows" in os -> System.getenv("LOCALAPPDATA")?.let(::File) ?: home?.resolve("AppData/Local")
            else -> System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() }?.let(::File) ?: home?.resolve(".cache")
        }
    }

    /** the contents of [name] in [folder] of the cache, null when it isn't there or caching is off */
    fun read(folder: String, name: String): ByteArray? {
        val file = directory?.resolve(folder)?.resolve(name) ?: return null
        return try {
            if (file.isFile) file.readBytes() else null
        } catch (e: Exception) {
            logger.warn { "could not read $file from the Vulkan cache: ${e.message}" }
            null
        }
    }

    /**
     * Keeps [bytes] as [name] in [folder] of the cache. They are written to a file of their own first and moved in its
     * place, so other runs never read half of them.
     */
    fun write(folder: String, name: String, bytes: ByteArray) {
        val target = directory?.resolve(folder) ?: return
        try {
            target.mkdirs()
            val temporary = Files.createTempFile(target.toPath(), name, ".tmp")
            try {
                Files.write(temporary, bytes)
                Files.move(temporary, target.resolve(name).toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                Files.deleteIfExists(temporary)
            }
        } catch (e: Exception) {
            logger.warn { "could not write $name to the Vulkan cache in $target: ${e.message}" }
        }
    }

    /** the SHA-256 of [parts] in hexadecimal, each part is ended by a zero so their boundaries count */
    fun hash(vararg parts: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in parts) {
            digest.update(part.toByteArray())
            digest.update(0)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
