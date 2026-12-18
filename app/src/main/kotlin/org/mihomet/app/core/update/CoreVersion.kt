package org.mihomet.app.core.update

import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.AppException

/** The fork revision orders releases of the same upstream version. It is not a SemVer prerelease. */
@ConsistentCopyVisibility
internal data class CoreVersion private constructor(
    private val major: Int,
    private val minor: Int,
    private val patch: Int,
    private val revision: Int
) : Comparable<CoreVersion> {
    override fun compareTo(other: CoreVersion): Int =
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch }, { it.revision })

    override fun toString() = "v$major.$minor.$patch-mihomet.$revision"

    companion object {
        private const val NUMBER = "(0|[1-9][0-9]{0,8})"
        private val pattern = Regex("""(?:core-v|v)?$NUMBER\.$NUMBER\.$NUMBER-mihomet\.$NUMBER""")

        fun parse(raw: String): CoreVersion? {
            val match = pattern.matchEntire(raw.trim()) ?: return null
            val (major, minor, patch, revision) = match.destructured
            return CoreVersion(major.toInt(), minor.toInt(), patch.toInt(), revision.toInt())
        }
    }
}

internal data class CoreVersions(val bundled: CoreVersion, val installed: CoreVersion?) {
    val root: CoreVersion = maxOf(bundled, installed ?: bundled)

    fun requireInstallable(tag: String): CoreVersion = CoreVersion.parse(tag)?.takeIf { it >= root }
        ?: throw AppException(AppErrorCode.CORE_UPDATE_INCOMPATIBLE)
}
