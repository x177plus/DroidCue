package dev.droidcue.app.update

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

sealed interface UpdateDownloadResult {
    data object Success : UpdateDownloadResult
    data class Failure(val message: String) : UpdateDownloadResult
}

/**
 * HTTP client for the GitHub Releases API (direct, falling back to gh-proxy-fronted GitHub API)
 * and APK downloads that try the GitHub direct URL first and switch to gh-proxy on failure
 * or a too-slow transfer.
 */
class UpdateClient(
    private val client: OkHttpClient,
    private val latestReleaseUrl: String = UpdateConfig.LATEST_RELEASE_API,
    private val ghProxyLatestReleaseUrl: String? = UpdateConfig.GH_PROXY_LATEST_RELEASE_API,
    private val githubCheckTimeoutMs: Long = DEFAULT_GITHUB_CHECK_TIMEOUT_MS,
    private val fallbackCheckTimeoutMs: Long = DEFAULT_FALLBACK_CHECK_TIMEOUT_MS,
    private val slowMirrorWindowMs: Long = DEFAULT_SLOW_MIRROR_WINDOW_MS,
    private val slowMirrorMinBytes: Long = DEFAULT_SLOW_MIRROR_MIN_BYTES,
) {
    private sealed interface FetchOnce {
        data class Done(val check: LatestReleaseCheck) : FetchOnce
        data class Failed(val message: String) : FetchOnce
    }

    suspend fun fetchLatestRelease(currentVersion: String): LatestReleaseCheck = withContext(Dispatchers.IO) {
        val github = fetchReleaseOnce(
            url = latestReleaseUrl,
            source = ReleaseSource.GITHUB,
            currentVersion = currentVersion,
            timeoutMs = githubCheckTimeoutMs,
        )
        if (github is FetchOnce.Done) {
            val check = github.check
            if (check is LatestReleaseCheck.UpdateAvailable || check is LatestReleaseCheck.UpToDate) {
                return@withContext check
            }
        }
        val githubFailure = github.failureMessage()
        val proxyUrl = ghProxyLatestReleaseUrl
            ?: return@withContext LatestReleaseCheck.Failure(githubFailure)
        val ghProxy = fetchReleaseOnce(
            url = proxyUrl,
            source = ReleaseSource.GH_PROXY,
            currentVersion = currentVersion,
            timeoutMs = fallbackCheckTimeoutMs,
        )
        if (ghProxy is FetchOnce.Done) {
            val check = ghProxy.check
            if (check is LatestReleaseCheck.UpdateAvailable || check is LatestReleaseCheck.UpToDate) {
                return@withContext check
            }
        }
        val ghProxyFailure = ghProxy.failureMessage()
        LatestReleaseCheck.Failure(combineCheckFailures(githubFailure, ghProxyFailure))
    }

    private fun FetchOnce.failureMessage(): String = when (this) {
        is FetchOnce.Failed -> message
        is FetchOnce.Done -> (check as LatestReleaseCheck.Failure).message
    }

    private fun combineCheckFailures(githubFailure: String, ghProxyFailure: String): String {
        if (githubFailure == ghProxyFailure) return githubFailure
        return "${CHECK_FAILURE_PREFIX}GitHub：${failureReason("GitHub", githubFailure)}；" +
            "gh-proxy：${failureReason("gh-proxy", ghProxyFailure)}"
    }

    private fun failureReason(label: String, failure: String): String =
        failure.removePrefix(CHECK_FAILURE_PREFIX).removePrefix("$label ")

    private fun fetchReleaseOnce(
        url: String,
        source: ReleaseSource,
        currentVersion: String,
        timeoutMs: Long,
    ): FetchOnce {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "${UpdateConfig.USER_AGENT}/$currentVersion")
            .get()
            .build()
        val apiLabel = source.label
        return try {
            val call = client.newCall(request)
            if (timeoutMs > 0L) call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
            call.execute().use { response ->
                when {
                    response.code == 404 -> FetchOnce.Failed("仓库尚未发布 Release")
                    response.code == 403 || response.code == 429 -> {
                        val rateLimited = response.code == 429 ||
                            response.header("X-RateLimit-Remaining") == "0"
                        FetchOnce.Failed(
                            if (rateLimited) "$apiLabel API 请求过于频繁，请稍后重试"
                            else "${CHECK_FAILURE_PREFIX}HTTP ${response.code}"
                        )
                    }
                    !response.isSuccessful -> FetchOnce.Failed("${CHECK_FAILURE_PREFIX}HTTP ${response.code}")
                    else -> {
                        val text = readLimitedText(response.body, UpdateConfig.MAX_JSON_BYTES)
                        if (text == null) {
                            FetchOnce.Failed("${CHECK_FAILURE_PREFIX}响应数据过大或为空")
                        } else {
                            FetchOnce.Done(UpdateReleasePolicy.checkLatestRelease(text, currentVersion))
                        }
                    }
                }
            }
        } catch (e: IOException) {
            FetchOnce.Failed("${CHECK_FAILURE_PREFIX}网络错误（${e.message ?: "连接失败"}）")
        } catch (e: IllegalArgumentException) {
            FetchOnce.Failed("${CHECK_FAILURE_PREFIX}${e.message ?: "地址无效"}")
        }
    }

    suspend fun downloadApk(
        release: ReleaseInfo,
        targetFile: File,
        onProgress: (bytesDone: Long, bytesTotal: Long) -> Unit,
    ): UpdateDownloadResult = withContext(Dispatchers.IO) {
        val parent = targetFile.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return@withContext UpdateDownloadResult.Failure("下载更新失败：无法创建缓存目录")
        }
        val urls = release.asset.allDownloadUrls.filter { it.startsWith("https://", ignoreCase = true) }
        if (urls.isEmpty()) {
            return@withContext UpdateDownloadResult.Failure("下载更新失败：没有可用的下载地址")
        }
        val failures = mutableListOf<Pair<String, String>>()
        for (url in urls) {
            val failure = downloadFromUrl(url, release, targetFile, onProgress)
            if (failure == null) return@withContext UpdateDownloadResult.Success
            failures += mirrorLabel(url) to failure
        }
        if (failures.size == 1) {
            // Keep the exact single-mirror failure message.
            UpdateDownloadResult.Failure(failures.single().second)
        } else {
            val detail = failures.joinToString("；") { (label, message) ->
                "$label：${message.removePrefix(DOWNLOAD_FAILURE_PREFIX)}"
            }
            UpdateDownloadResult.Failure("${DOWNLOAD_FAILURE_PREFIX}$detail")
        }
    }

    private fun mirrorLabel(url: String): String {
        val host = runCatching { java.net.URI(url).host.orEmpty() }.getOrDefault("").lowercase()
        return when {
            host.contains("gh-proxy") -> "gh-proxy"
            host.contains("github") -> "GitHub"
            host.isNotBlank() -> host
            else -> "镜像"
        }
    }

    private fun downloadFromUrl(
        url: String,
        release: ReleaseInfo,
        targetFile: File,
        onProgress: (bytesDone: Long, bytesTotal: Long) -> Unit,
    ): String? {
        val part = File(targetFile.parentFile, "${targetFile.name}.part")
        part.delete()
        targetFile.delete()
        var committed = false
        try {
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/octet-stream")
                .header("User-Agent", "${UpdateConfig.USER_AGENT}/${release.version}")
                .get()
                .build()
            val response = downloadHttpClient.newCall(request).execute()
            val failure = try {
                streamResponseToPart(
                    response = response,
                    expectedSizeHint = release.asset.sizeBytes,
                    part = part,
                    targetFile = targetFile,
                    onProgress = onProgress,
                )
            } finally {
                runCatching { response.close() }
            }
            if (failure != null) return failure
            committed = true
            return null
        } catch (e: IOException) {
            return "${DOWNLOAD_FAILURE_PREFIX}网络错误（${e.message ?: "连接失败"}）"
        } catch (e: SecurityException) {
            return "${DOWNLOAD_FAILURE_PREFIX}${e.message ?: "没有写入缓存目录的权限"}"
        } finally {
            if (!committed) {
                part.delete()
                targetFile.delete()
            }
        }
    }

    private fun streamResponseToPart(
        response: okhttp3.Response,
        expectedSizeHint: Long?,
        part: File,
        targetFile: File,
        onProgress: (bytesDone: Long, bytesTotal: Long) -> Unit,
    ): String? {
        if (!response.isSuccessful) {
            return "${DOWNLOAD_FAILURE_PREFIX}HTTP ${response.code}"
        }
        val body = response.body ?: return "${DOWNLOAD_FAILURE_PREFIX}响应为空"
        val expectedBytes = expectedSizeHint?.takeIf { it > 0L }
            ?: body.contentLength().takeIf { it > 0L }
        if (expectedBytes != null && expectedBytes > UpdateConfig.MAX_APK_BYTES) {
            return "更新包过大（超过 ${UpdateConfig.MAX_APK_BYTES / (1024L * 1024L)} MB）"
        }
        val total = expectedBytes ?: 0L
        onProgress(0L, total)
        var bytesDone = 0L
        var lastReported = 0L
        val startedAtNanos = System.nanoTime()
        val input = body.byteStream()
        val output = FileOutputStream(part)
        try {
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                bytesDone += read
                if (bytesDone > UpdateConfig.MAX_APK_BYTES) {
                    return "更新包过大（超过 ${UpdateConfig.MAX_APK_BYTES / (1024L * 1024L)} MB）"
                }
                output.write(buffer, 0, read)
                if (slowMirrorWindowMs > 0L && bytesDone < slowMirrorMinBytes &&
                    System.nanoTime() - startedAtNanos >= slowMirrorWindowMs * 1_000_000L
                ) {
                    return "${DOWNLOAD_FAILURE_PREFIX}下载速度过慢"
                }
                if (bytesDone - lastReported >= 128L * 1024L ||
                    (expectedBytes != null && bytesDone == expectedBytes)
                ) {
                    lastReported = bytesDone
                    onProgress(bytesDone, total)
                }
            }
            output.flush()
        } finally {
            runCatching { output.close() }
            runCatching { input.close() }
        }
        val actual = part.length()
        if (actual <= 0L) {
            return "${DOWNLOAD_FAILURE_PREFIX}安装包为空"
        }
        if (expectedBytes != null && actual != expectedBytes) {
            return "APK 文件下载不完整（期望 $expectedBytes 字节，实际 $actual 字节）"
        }
        if (!part.renameTo(targetFile)) {
            val copied = runCatching { part.copyTo(targetFile, overwrite = true) }.isSuccess
            if (!copied) {
                return "${DOWNLOAD_FAILURE_PREFIX}无法保存安装包"
            }
            part.delete()
        }
        onProgress(actual, actual)
        return null
    }

    private fun readLimitedText(body: ResponseBody?, limit: Long): String? {
        if (body == null) return null
        val contentLength = body.contentLength()
        if (contentLength > limit) return null
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        body.byteStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > limit) return null
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray().toString(Charsets.UTF_8)
    }

    private val downloadHttpClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(DOWNLOAD_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(DOWNLOAD_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    companion object {
        private const val CHECK_FAILURE_PREFIX = "检查更新失败："
        private const val DOWNLOAD_FAILURE_PREFIX = "下载更新失败："
        const val DEFAULT_GITHUB_CHECK_TIMEOUT_MS = 5_000L
        const val DEFAULT_FALLBACK_CHECK_TIMEOUT_MS = 15_000L
        const val DEFAULT_SLOW_MIRROR_WINDOW_MS = 10_000L
        const val DEFAULT_SLOW_MIRROR_MIN_BYTES = 256L * 1024L
        private const val DOWNLOAD_CONNECT_TIMEOUT_SECONDS = 6L
        private const val DOWNLOAD_READ_TIMEOUT_SECONDS = 20L

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
