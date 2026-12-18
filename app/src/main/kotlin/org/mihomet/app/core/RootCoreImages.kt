package org.mihomet.app.core

import org.mihomet.app.core.capabilities.CapabilityDiscovery
import org.mihomet.app.core.capabilities.OwnedCoreExecutable
import org.mihomet.app.core.capabilities.OwnedRootExecutable
import org.mihomet.app.core.update.CoreVersion
import org.mihomet.app.core.update.CoreVersions
import java.io.File
import java.nio.file.Files

/** A missing image can be provisioned. Unknown versions never authorize overwriting a nonempty image. */
internal fun shouldCopyBundledCore(
    installedVersion: String?,
    bundledVersion: String?,
    installedSize: Long,
    bundledSize: Long,
    sameDigest: Boolean = true
): Boolean {
    if (installedSize <= 0) return true
    val installed = installedVersion?.let(CoreVersion::parse) ?: throw AppException(AppErrorCode.CORE_DISCOVERY_INVALID)
    val bundled = bundledVersion?.let(CoreVersion::parse) ?: throw AppException(AppErrorCode.CORE_DISCOVERY_INVALID)
    return installed < bundled || installed == bundled && (installedSize != bundledSize || !sameDigest)
}

/** Copy missing assets before -t; a first root start cannot rely on an earlier daemon's data dir. */
internal fun rootGeoDatabasesCommand(directory: File): String {
    val quote = OwnedRootExecutable::quote
    return "mkdir -p ${CoreConstants.ROOT_RUN_DIR} && " + listOf("geoip.metadb", "geosite.dat").joinToString(" && ") { name ->
        val source = quote(File(directory, name).path)
        val target = "${CoreConstants.ROOT_RUN_DIR}/$name"
        "if [ ! -s $target ]; then cp $source $target.next && chmod 644 $target.next && mv -f $target.next $target; fi"
    }
}

/** All callers hold the update mutex. Version strings rank images, never grant capabilities. */
internal class RootCoreImages(
    private val bundled: File,
    private val execute: (String) -> List<String>? = { OwnedRootExecutable.rootCommand(it) },
    private val rootVersion: suspend (String) -> CoreVersion = { path ->
        CapabilityDiscovery.version(listOf("su", "-c", OwnedRootExecutable.probeCommand(path, 3, "-v")))
    }
) {
    private val installed = CoreConstants.ROOT_BIN_PATH

    private fun installedSize(): Long = execute("if [ -f $installed ]; then stat -c %s $installed; else echo 0; fi")
        ?.singleOrNull()?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
        ?: throw AppException(AppErrorCode.CORE_DISCOVERY_FAILED)

    private suspend fun bundledInfo(): Pair<String, CoreVersion> {
        val key = bundledFileKey(bundled)
        val cached = cachedBundledInfo?.takeIf { key != null && it.first == key }
        if (cached != null) return cached.second
        val version = CapabilityDiscovery.version(listOf(bundled.path, "-v"))
        val digest = OwnedCoreExecutable.digest(bundled)
        val info = digest to version
        if (key != null) cachedBundledInfo = key to info
        return info
    }

    suspend fun versions(includeRoot: Boolean): CoreVersions = CoreVersions(
        bundledInfo().second,
        if (includeRoot && installedSize() > 0) OwnedRootExecutable.open(installed, execute).use {
            rootVersion(it.path).also { _ -> it.verify() }
        } else null
    )

    /** Launch from a private copy. Only a ready, admitted daemon may promote its own inode. */
    suspend fun <T> withBootstrap(block: suspend (OwnedRootExecutable, suspend () -> Unit) -> T): T {
        if (execute("mkdir -p ${CoreConstants.ROOT_BIN_DIR} ${CoreConstants.ROOT_RUN_DIR}") == null) {
            throw AppException(AppErrorCode.CORE_ROOT_INSTALL_FAILED)
        }
        val (digest, version) = bundledInfo()
        val size = installedSize()
        if (size > 0) {
            OwnedRootExecutable.open(installed, execute).use { existing ->
                val same = existing.identity.substringAfterLast(':') == digest
                val current = if (same) version else rootVersion(existing.path)
                if (!shouldCopyBundledCore(current.toString(), version.toString(), size, bundled.length(), same)) {
                    if (!same) existing.verify()
                    return block(existing) {}
                }
            }
        }
        return OwnedRootExecutable.open(bundled.path, execute).use { image ->
            image.verify(digest)
            block(image) { image.installUpdate(digest, version) {} }
        }
    }

    private companion object {
        @Volatile
        private var cachedBundledInfo: Pair<String, Pair<String, CoreVersion>>? = null

        private fun bundledFileKey(file: File): String? = runCatching {
            val attrs = Files.readAttributes(file.toPath(), "unix:dev,ino,size,lastModifiedTime,ctime")
            "${file.canonicalPath}:${attrs["dev"]}:${attrs["ino"]}:${attrs["size"]}:${attrs["lastModifiedTime"]}:${attrs["ctime"]}"
        }.getOrNull()
    }
}
