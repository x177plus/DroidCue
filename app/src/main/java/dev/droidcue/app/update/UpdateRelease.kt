package dev.droidcue.app.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.net.URI

/** Release endpoints (GitHub API direct or via gh-proxy) and download limits for DroidCue's in-app updater. */
object UpdateConfig {
    const val REPO_OWNER = "x177plus"
    const val REPO_NAME = "DroidCue"
    const val LATEST_RELEASE_API = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
    const val RELEASES_PAGE = "https://github.com/$REPO_OWNER/$REPO_NAME/releases"
    const val GH_PROXY_PREFIX = "https://gh-proxy.com/"
    const val GH_PROXY_LATEST_RELEASE_API = GH_PROXY_PREFIX + LATEST_RELEASE_API
    const val WEBSITE_URL = "https://app.177.plus/DroidCue/"
    const val ANDROID_DOWNLOAD_URL = "https://app.177.plus/DroidCue/?platform=android#download"
    const val USER_AGENT = "DroidCue"
    const val MAX_JSON_BYTES = 2L * 1024L * 1024L
    const val MAX_APK_BYTES = 300L * 1024L * 1024L
    const val UPDATE_DIR = "updates"
    const val UPDATE_FILE = "droidcue-update.apk"
}

/** Release API origin: GitHub direct or the gh-proxy mirror that fronts the same GitHub API. */
enum class ReleaseSource(val label: String) {
    GITHUB("GitHub"),
    GH_PROXY("gh-proxy"),
}

data class UpdateAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long?,
    val mirrorUrls: List<String> = emptyList(),
) {
    /** Primary download URL followed by mirror fallbacks, de-duplicated in order. */
    val allDownloadUrls: List<String>
        get() = (listOf(downloadUrl) + mirrorUrls).distinct()
}

data class ReleaseInfo(
    val tagName: String,
    val version: String,
    val title: String,
    val notes: String,
    val htmlUrl: String,
    val asset: UpdateAsset,
)

sealed interface LatestReleaseCheck {
    data class UpdateAvailable(val release: ReleaseInfo) : LatestReleaseCheck
    data class UpToDate(val latestVersion: String) : LatestReleaseCheck
    data class Failure(val message: String) : LatestReleaseCheck
}

/** Pure-JVM GitHub release parsing and semantic-version comparison (unit-testable). */
object UpdateReleasePolicy {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val versionRegex = Regex(
        """^[vV]?(\d+(?:\.\d+){0,3})(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$"""
    )

    private data class ParsedVersion(val core: List<String>, val prerelease: List<String>?)

    fun checkLatestRelease(jsonText: String, currentVersion: String): LatestReleaseCheck {
        val root = runCatching { json.parseToJsonElement(jsonText).jsonObject }
            .getOrElse { return LatestReleaseCheck.Failure("Release 数据解析失败") }
        val tagName = root.stringOrNull("tag_name")?.trim().orEmpty()
        if (tagName.isBlank()) {
            return LatestReleaseCheck.Failure("Release 缺少版本号（tag_name）")
        }
        val latest = parseVersion(tagName)
            ?: return LatestReleaseCheck.Failure("Release 版本号无法解析：$tagName")
        if (parseVersion(currentVersion) == null) {
            return LatestReleaseCheck.Failure("当前版本号无法解析")
        }
        val latestVersion = normalizeVersion(tagName)
        val comparison = compareParsed(latest, parseVersion(currentVersion)!!)
        if (comparison <= 0) {
            return LatestReleaseCheck.UpToDate(latestVersion)
        }
        val assets = root.arrayOrEmpty("assets").mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val name = obj.stringOrNull("name")?.trim().orEmpty()
            val directUrl = stripGhProxyPrefix(
                obj.stringOrNull("browser_download_url")?.trim().orEmpty()
            )
            if (name.isBlank() || !isHttpsUrl(directUrl)) return@mapNotNull null
            val size = (obj["size"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }
            UpdateAsset(name = name, downloadUrl = directUrl, sizeBytes = size)
        }
        val parsedAsset = chooseApkAsset(assets)
            ?: return LatestReleaseCheck.Failure("该 Release 没有可下载的 APK 安装包")
        val mirrorUrl = ghProxyUrl(parsedAsset.downloadUrl)
        val asset = if (mirrorUrl != parsedAsset.downloadUrl) {
            parsedAsset.copy(mirrorUrls = (parsedAsset.mirrorUrls + mirrorUrl).distinct())
        } else {
            parsedAsset
        }
        val title = root.stringOrNull("name")?.trim().orEmpty().ifBlank { tagName }
        val notes = root.stringOrNull("body")?.replace("\r\n", "\n")?.trim().orEmpty()
        val htmlUrl = stripGhProxyPrefix(root.stringOrNull("html_url")?.trim().orEmpty())
            .takeIf { isHttpsUrl(it) }
            ?: UpdateConfig.RELEASES_PAGE
        return LatestReleaseCheck.UpdateAvailable(
            ReleaseInfo(
                tagName = tagName,
                version = latestVersion,
                title = title,
                notes = notes,
                htmlUrl = htmlUrl,
                asset = asset,
            )
        )
    }

    /** Selects the best APK asset: exact `app-release.apk`, then DroidCue-named APKs, then any APK. */
    fun chooseApkAsset(assets: List<UpdateAsset>): UpdateAsset? {
        val apks = assets.filter { it.name.endsWith(".apk", ignoreCase = true) && isHttpsUrl(it.downloadUrl) }
        return apks.sortedWith(
            compareBy<UpdateAsset> { asset ->
                when {
                    asset.name.equals("app-release.apk", ignoreCase = true) -> 0
                    asset.name.contains("droidcue", ignoreCase = true) -> 1
                    else -> 2
                }
            }.thenBy { it.name.lowercase() }
        ).firstOrNull()
    }

    /** Returns null if either input is not a supported dotted version (optional leading `v`/`V`). */
    fun compareVersions(left: String, right: String): Int? {
        val a = parseVersion(left) ?: return null
        val b = parseVersion(right) ?: return null
        return compareParsed(a, b)
    }

    fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V")

    private fun parseVersion(raw: String): ParsedVersion? {
        val match = versionRegex.matchEntire(raw.trim()) ?: return null
        val core = match.groupValues[1].split('.')
        val pre = match.groupValues[2].takeIf { it.isNotBlank() }?.split('.', '-')
        return ParsedVersion(core, pre)
    }

    private fun compareParsed(a: ParsedVersion, b: ParsedVersion): Int {
        val maxCore = maxOf(a.core.size, b.core.size)
        for (i in 0 until maxCore) {
            val left = a.core.getOrNull(i) ?: "0"
            val right = b.core.getOrNull(i) ?: "0"
            val cmp = compareNumeric(left, right)
            if (cmp != 0) return cmp
        }
        if (a.prerelease == null && b.prerelease == null) return 0
        if (a.prerelease == null) return 1
        if (b.prerelease == null) return -1
        val maxPre = maxOf(a.prerelease.size, b.prerelease.size)
        for (i in 0 until maxPre) {
            val left = a.prerelease.getOrNull(i) ?: return -1
            val right = b.prerelease.getOrNull(i) ?: return 1
            val leftNumeric = left.all { it.isDigit() }
            val rightNumeric = right.all { it.isDigit() }
            val cmp = when {
                leftNumeric && rightNumeric -> compareNumeric(left, right)
                leftNumeric -> -1
                rightNumeric -> 1
                else -> left.compareTo(right)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }

    private fun compareNumeric(left: String, right: String): Int {
        val a = left.trimStart('0').ifEmpty { "0" }
        val b = right.trimStart('0').ifEmpty { "0" }
        if (a.length != b.length) return a.length.compareTo(b.length)
        return a.compareTo(b)
    }

    /** Recovers the GitHub URL when an API payload (for example via gh-proxy) echoes a proxied link. */
    private fun stripGhProxyPrefix(url: String): String =
        if (url.startsWith(UpdateConfig.GH_PROXY_PREFIX, ignoreCase = true)) {
            url.substring(UpdateConfig.GH_PROXY_PREFIX.length)
        } else {
            url
        }

    private fun ghProxyUrl(githubUrl: String): String =
        if (githubUrl.startsWith(UpdateConfig.GH_PROXY_PREFIX, ignoreCase = true)) {
            githubUrl
        } else {
            UpdateConfig.GH_PROXY_PREFIX + githubUrl
        }

    private fun isHttpsUrl(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true) &&
            runCatching { URI(url).scheme.equals("https", ignoreCase = true) }.getOrDefault(false)

    private fun JsonObject.stringOrNull(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (!primitive.isString && primitive.content == "null") return null
        return primitive.contentOrNull
    }

    private fun JsonObject.arrayOrEmpty(key: String): JsonArray =
        runCatching { this[key]?.jsonArray }.getOrNull() ?: JsonArray(emptyList())
}
