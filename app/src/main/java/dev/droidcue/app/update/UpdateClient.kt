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

/** HTTP client for the public GitHub Releases API and APK asset downloads. */
class UpdateClient(
    private val client: OkHttpClient,
    private val latestReleaseUrl: String = UpdateConfig.LATEST_RELEASE_API,
) {
    suspend fun fetchLatestRelease(currentVersion: String): LatestReleaseCheck = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(latestReleaseUrl)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "${UpdateConfig.USER_AGENT}/$currentVersion")
            .get()
            .build()
        try {
            client.newCall(request).execute().use { response ->
                when {
                    response.code == 404 -> LatestReleaseCheck.Failure("仓库尚未发布 Release")
                    response.code == 403 || response.code == 429 -> {
                        val rateLimited = response.code == 429 ||
                            response.header("X-RateLimit-Remaining") == "0"
                        LatestReleaseCheck.Failure(
                            if (rateLimited) "GitHub API 请求过于频繁，请稍后重试"
                            else "检查更新失败：HTTP ${response.code}"
                        )
                    }
                    !response.isSuccessful -> LatestReleaseCheck.Failure("检查更新失败：HTTP ${response.code}")
                    else -> {
                        val text = readLimitedText(response.body, UpdateConfig.MAX_JSON_BYTES)
                        if (text == null) {
                            LatestReleaseCheck.Failure("检查更新失败：响应数据过大或为空")
                        } else {
                            UpdateReleasePolicy.checkLatestRelease(text, currentVersion)
                        }
                    }
                }
            }
        } catch (e: IOException) {
            LatestReleaseCheck.Failure("检查更新失败：网络错误（${e.message ?: "连接失败"}）")
        } catch (e: IllegalArgumentException) {
            LatestReleaseCheck.Failure("检查更新失败：${e.message ?: "地址无效"}")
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
        val part = File(parent, "${targetFile.name}.part")
        part.delete()
        targetFile.delete()
        var committed = false
        try {
            val request = Request.Builder()
                .url(release.asset.downloadUrl)
                .header("Accept", "application/octet-stream")
                .header("User-Agent", "${UpdateConfig.USER_AGENT}/${release.version}")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext UpdateDownloadResult.Failure("下载更新失败：HTTP ${response.code}")
                }
                val body = response.body
                    ?: return@withContext UpdateDownloadResult.Failure("下载更新失败：响应为空")
                val expectedBytes = release.asset.sizeBytes?.takeIf { it > 0L }
                    ?: body.contentLength().takeIf { it > 0L }
                if (expectedBytes != null && expectedBytes > UpdateConfig.MAX_APK_BYTES) {
                    return@withContext UpdateDownloadResult.Failure(
                        "更新包过大（超过 ${UpdateConfig.MAX_APK_BYTES / (1024L * 1024L)} MB）"
                    )
                }
                val total = expectedBytes ?: 0L
                onProgress(0L, total)
                var bytesDone = 0L
                var lastReported = 0L
                body.byteStream().use { input ->
                    FileOutputStream(part).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            bytesDone += read
                            if (bytesDone > UpdateConfig.MAX_APK_BYTES) {
                                return@withContext UpdateDownloadResult.Failure(
                                    "更新包过大（超过 ${UpdateConfig.MAX_APK_BYTES / (1024L * 1024L)} MB）"
                                )
                            }
                            output.write(buffer, 0, read)
                            if (bytesDone - lastReported >= 128L * 1024L || (expectedBytes != null && bytesDone == expectedBytes)) {
                                lastReported = bytesDone
                                onProgress(bytesDone, total)
                            }
                        }
                        output.flush()
                    }
                }
                val actual = part.length()
                if (actual <= 0L) {
                    return@withContext UpdateDownloadResult.Failure("下载更新失败：安装包为空")
                }
                if (expectedBytes != null && actual != expectedBytes) {
                    return@withContext UpdateDownloadResult.Failure(
                        "APK 文件下载不完整（期望 $expectedBytes 字节，实际 $actual 字节）"
                    )
                }
                if (!part.renameTo(targetFile)) {
                    val copied = runCatching { part.copyTo(targetFile, overwrite = true) }.isSuccess
                    if (!copied) {
                        return@withContext UpdateDownloadResult.Failure("下载更新失败：无法保存安装包")
                    }
                    part.delete()
                }
                committed = true
                onProgress(actual, actual)
                UpdateDownloadResult.Success
            }
        } catch (e: IOException) {
            UpdateDownloadResult.Failure("下载更新失败：网络错误（${e.message ?: "连接失败"}）")
        } catch (e: SecurityException) {
            UpdateDownloadResult.Failure("下载更新失败：${e.message ?: "没有写入缓存目录的权限"}")
        } finally {
            if (!committed) {
                part.delete()
                targetFile.delete()
            }
        }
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

    companion object {
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
