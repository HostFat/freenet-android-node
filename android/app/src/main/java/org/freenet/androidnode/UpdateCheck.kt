package org.freenet.androidnode

import java.io.IOException

internal data class SemVer(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val extra: Int = 0,
) : Comparable<SemVer> {
    override fun compareTo(other: SemVer): Int =
        compareValuesBy(this, other, SemVer::major, SemVer::minor, SemVer::patch, SemVer::extra)

    override fun toString(): String =
        if (extra == 0) "$major.$minor.$patch" else "$major.$minor.$patch.$extra"

    companion object {
        fun parse(raw: String?): SemVer? {
            val value = raw?.trim()?.removePrefix("v").orEmpty()
            val match = VERSION.matchEntire(value) ?: return null
            return SemVer(
                match.groupValues[1].toInt(),
                match.groupValues[2].toInt(),
                match.groupValues[3].toInt(),
                match.groupValues[4].ifBlank { "0" }.toInt(),
            )
        }

        fun parseFromCoreBuildInfo(info: String?): SemVer? {
            val match = CORE_INFO.find(info.orEmpty()) ?: return null
            return parse(match.groupValues[1])
        }

        private val VERSION = Regex("""^(\d+)\.(\d+)\.(\d+)(?:\.(\d+))?$""")
        private val CORE_INFO = Regex("""Freenet core (\d+\.\d+\.\d+)""")
    }
}

internal enum class UpdateKind {
    None,
    CoreOnly,
    ApkAvailable,
}

internal data class UpdateDecision(
    val kind: UpdateKind,
    val message: String? = null,
    val releaseUrl: String? = null,
    val apkVersion: SemVer? = null,
)

internal object UpdateUrls {
    const val CORE_RELEASES_PAGE =
        "https://github.com/freenet/freenet-core/releases/latest"
    const val APK_RELEASES_PAGE =
        "https://github.com/HostFat/freenet-android-node/releases/latest"
    const val WORKER_RELEASES =
        "https://freenet-android-crash-inbox.hostfat.workers.dev/v1/releases"
    // Cached ~5 minutes by Fastly (query strings do not bypass its cache key).
    // Automatic background checks read this first; manual checks query GitHub first.
    const val STATIC_RELEASES =
        "https://raw.githubusercontent.com/HostFat/freenet-android-node/updates/releases.json"
}

internal enum class UpdateSource {
    StaticFeed,
    Worker,
    GitHub,
}

/**
 * Automatic background checks prioritize CDN-cached feeds to avoid hitting GitHub
 * rate limits across many devices. Manual "Check for updates" taps prioritize
 * GitHub directly so newly published releases appear immediately without waiting
 * for Fastly (5m) or Cloudflare Worker (10m) caches to expire, still falling back
 * to the cached feeds if GitHub is rate-limited or unreachable.
 */
internal fun updateSourceOrder(force: Boolean): List<UpdateSource> =
    if (force) {
        listOf(UpdateSource.GitHub, UpdateSource.StaticFeed, UpdateSource.Worker)
    } else {
        listOf(UpdateSource.StaticFeed, UpdateSource.Worker, UpdateSource.GitHub)
    }

internal fun <T> resolveReleases(
    force: Boolean,
    fetchStatic: () -> T?,
    fetchWorker: () -> T?,
    fetchGitHub: () -> T,
): T {
    var lastError: Throwable? = null
    for (source in updateSourceOrder(force)) {
        val result = runCatching {
            when (source) {
                UpdateSource.StaticFeed -> fetchStatic()
                UpdateSource.Worker -> fetchWorker()
                UpdateSource.GitHub -> fetchGitHub()
            }
        }
        val value = result.getOrNull()
        if (value != null) {
            return value
        }
        result.exceptionOrNull()?.let { lastError = it }
    }
    throw lastError ?: IOException("Could not fetch release information")
}

internal fun versionFromReleaseLocation(location: String): SemVer? {
    val path = location.substringBefore('?').substringBefore('#').trimEnd('/')
    val tag = path.substringAfterLast("/releases/tag/", missingDelimiterValue = "")
        .ifBlank { path.substringAfterLast('/') }
    return SemVer.parse(tag)
}

internal data class AtomRelease(
    val version: SemVer,
    val htmlUrl: String?,
)

private val ATOM_ENTRY_REGEX = Regex("""<entry\b[^>]*>(.*?)</entry>""", RegexOption.DOT_MATCHES_ALL)
private val ATOM_LINK_HREF_REGEX = Regex("""<link\b[^>]*\bhref="([^"]+)"""")
private val ATOM_TITLE_REGEX = Regex("""<title\b[^>]*>([^<]+)</title>""")

/**
 * Parses GitHub's `/releases.atom` feed and returns the highest SemVer entry.
 * Used as a lightweight, non-rate-limited fallback when `api.github.com`
 * rejects unauthenticated pre-release checks with HTTP 403/429.
 */
internal fun parseNewestReleaseFromAtom(xml: String): AtomRelease? {
    var best: AtomRelease? = null
    for (entryMatch in ATOM_ENTRY_REGEX.findAll(xml)) {
        val entry = entryMatch.groupValues[1]
        val rawLink = ATOM_LINK_HREF_REGEX.find(entry)?.groupValues?.getOrNull(1)?.trim()
            ?.ifBlank { null }
        val title = ATOM_TITLE_REGEX.find(entry)?.groupValues?.getOrNull(1)?.trim()
            ?.ifBlank { null }
        val version = rawLink?.let(::versionFromReleaseLocation)
            ?: title?.let(SemVer::parse)
            ?: continue
        val htmlUrl = rawLink?.takeIf {
            it.startsWith("https://", ignoreCase = true) ||
                it.startsWith("http://", ignoreCase = true)
        }
        if (best == null || version > best.version) {
            best = AtomRelease(version = version, htmlUrl = htmlUrl)
        }
    }
    return best
}

internal fun effectiveInstalledAppVersion(installedApp: SemVer?, installedCore: SemVer?): SemVer? {
    val app = installedApp ?: return installedCore
    return if (app == SemVer(0, 1, 1)) installedCore else app
}

internal fun decideUpdate(
    installedCore: SemVer?,
    installedApp: SemVer?,
    githubCore: SemVer?,
    githubApk: SemVer?,
    githubApkReleaseUrl: String?,
    peerSeen: SemVer?,
): UpdateDecision {
    val installedAppEffective = effectiveInstalledAppVersion(installedApp, installedCore)
    val apkNewer = githubApk != null && installedAppEffective != null && githubApk > installedAppEffective
    if (apkNewer) {
        return UpdateDecision(
            kind = UpdateKind.ApkAvailable,
            message = "APK ${githubApk} is available (this device: $installedAppEffective).",
            releaseUrl = githubApkReleaseUrl ?: UpdateUrls.APK_RELEASES_PAGE,
            apkVersion = githubApk,
        )
    }

    val newestCore = listOfNotNull(githubCore, peerSeen).maxOrNull()
    val coreNewer = newestCore != null && installedCore != null && newestCore > installedCore
    if (coreNewer) {
        val source = when {
            peerSeen != null && githubCore != null && peerSeen >= githubCore && peerSeen > installedCore ->
                "peers"
            githubCore != null && githubCore > installedCore ->
                "GitHub"
            else ->
                "the network"
        }
        return UpdateDecision(
            kind = UpdateKind.CoreOnly,
            message = "Freenet $newestCore is out ($source); a matching APK is not published yet.",
            releaseUrl = UpdateUrls.CORE_RELEASES_PAGE,
        )
    }

    return UpdateDecision(
        kind = UpdateKind.None,
        message = "No update available.",
    )
}
