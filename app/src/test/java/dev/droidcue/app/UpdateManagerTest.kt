package dev.droidcue.app

import dev.droidcue.app.update.LatestReleaseCheck
import dev.droidcue.app.update.ReleaseInfo
import dev.droidcue.app.update.UpdateAsset
import dev.droidcue.app.update.UpdateClient
import dev.droidcue.app.update.UpdateConfig
import dev.droidcue.app.update.UpdateDownloadResult
import dev.droidcue.app.update.UpdateManager
import dev.droidcue.app.update.UpdateState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class UpdateManagerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun proxiedClient(): OkHttpClient = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .addInterceptor { chain ->
            val request = chain.request()
            if (request.url.host == "api.github.com" || request.url.host == "github.com") {
                val path = request.url.encodedPath + (request.url.encodedQuery?.let { "?$it" } ?: "")
                chain.proceed(request.newBuilder().url(server.url(path)).build())
            } else {
                chain.proceed(request)
            }
        }
        .build()

    private fun releaseJson(version: String, apkSize: Long): String = """
        {
          "tag_name": "v$version",
          "name": "DroidCue v$version",
          "body": "Fixes",
          "html_url": "https://github.com/x177plus/DroidCue/releases/tag/v$version",
          "assets": [
            {
              "name": "app-release.apk",
              "browser_download_url": "https://github.com/x177plus/DroidCue/releases/download/v$version/app-release.apk",
              "size": $apkSize
            }
          ]
        }
    """.trimIndent()

    @Test
    fun clientHandlesSuccessNotFoundAndErrors() = runBlocking {
        val client = UpdateClient(proxiedClient(), UpdateConfig.LATEST_RELEASE_API)
        server.enqueue(MockResponse().setBody(releaseJson("0.2.0", 4)))
        val available = client.fetchLatestRelease("0.1.0")
        assertTrue(available is LatestReleaseCheck.UpdateAvailable)
        assertEquals("0.2.0", (available as LatestReleaseCheck.UpdateAvailable).release.version)
        assertEquals("/repos/x177plus/DroidCue/releases/latest", server.takeRequest().path)

        server.enqueue(MockResponse().setResponseCode(404))
        val notFound = client.fetchLatestRelease("0.1.0")
        assertTrue(notFound is LatestReleaseCheck.Failure)
        assertEquals("仓库尚未发布 Release", (notFound as LatestReleaseCheck.Failure).message)

        server.enqueue(MockResponse().setResponseCode(403).setHeader("X-RateLimit-Remaining", "0"))
        val limited = client.fetchLatestRelease("0.1.0")
        assertTrue(limited is LatestReleaseCheck.Failure)
        assertEquals("GitHub API 请求过于频繁，请稍后重试", (limited as LatestReleaseCheck.Failure).message)

        server.enqueue(MockResponse().setResponseCode(500))
        val serverError = client.fetchLatestRelease("0.1.0")
        assertTrue(serverError is LatestReleaseCheck.Failure)
        assertEquals("检查更新失败：HTTP 500", (serverError as LatestReleaseCheck.Failure).message)
    }

    @Test
    fun downloadReportsProgressAndLeavesCompleteApk() = runBlocking {
        val payload = ByteArray(300 * 1024) { (it % 251).toByte() }
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))
        val target = File(tempFolder.newFolder("updates"), "droidcue-update.apk")
        val release = testRelease(payload.size.toLong())
        val progress = mutableListOf<Pair<Long, Long>>()
        val client = UpdateClient(proxiedClient(), UpdateConfig.LATEST_RELEASE_API)

        val result = client.downloadApk(release, target) { done, total -> progress += done to total }

        assertEquals(UpdateDownloadResult.Success, result)
        assertEquals(payload.toList(), target.readBytes().toList())
        assertFalse(File(target.parentFile, "${target.name}.part").exists())
        assertTrue(progress.isNotEmpty())
        assertEquals(payload.size.toLong(), progress.last().first)
        assertEquals(payload.size.toLong(), progress.last().second)
    }

    @Test
    fun downloadWithMultilineReleaseNotesUsesCleanUserAgent() = runBlocking {
        val payload = ByteArray(2048) { (it % 97).toByte() }
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))
        val target = File(tempFolder.newFolder("updates-ua"), "droidcue-update.apk")
        val release = testRelease(payload.size.toLong()).copy(
            notes = "## DroidCue v0.2.0\n\n- Fix one\n- Fix two",
        )
        val client = UpdateClient(proxiedClient(), UpdateConfig.LATEST_RELEASE_API)

        val result = client.downloadApk(release, target) { _, _ -> }

        assertEquals(UpdateDownloadResult.Success, result)
        assertEquals("DroidCue/0.2.0", server.takeRequest().getHeader("User-Agent"))
    }

    @Test
    fun downloadRejectsSizeMismatchAndRemovesPartialFile() = runBlocking {
        val payload = ByteArray(1024) { 1 }
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))
        val target = File(tempFolder.newFolder("updates-size"), "droidcue-update.apk")
        val release = testRelease(payload.size + 100L)
        val client = UpdateClient(proxiedClient(), UpdateConfig.LATEST_RELEASE_API)

        val result = client.downloadApk(release, target) { _, _ -> }

        assertTrue(result is UpdateDownloadResult.Failure)
        assertTrue((result as UpdateDownloadResult.Failure).message.contains("下载不完整"))
        assertFalse(target.exists())
        assertFalse(File(target.parentFile, "${target.name}.part").exists())
    }

    @Test
    fun downloadHttpErrorFailsWithoutLeavingFiles() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(502))
        val target = File(tempFolder.newFolder("updates-http"), "droidcue-update.apk")
        val client = UpdateClient(proxiedClient(), UpdateConfig.LATEST_RELEASE_API)

        val result = client.downloadApk(testRelease(100L), target) { _, _ -> }

        assertTrue(result is UpdateDownloadResult.Failure)
        assertEquals("下载更新失败：HTTP 502", (result as UpdateDownloadResult.Failure).message)
        assertFalse(target.exists())
    }

    @Test
    fun managerChecksThenDownloadsAndVerifiesApk() {
        val payload = "apk-bytes".toByteArray()
        server.enqueue(MockResponse().setBody(releaseJson("0.2.0", payload.size.toLong())))
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))
        val dir = tempFolder.newFolder("manager-updates")
        val client = UpdateClient(proxiedClient(), UpdateConfig.LATEST_RELEASE_API)
        val manager = UpdateManager(
            currentVersion = "0.1.0",
            client = client,
            downloadsDir = dir,
            verifyApk = { file, _ -> if (file.readBytes().contentEquals(payload)) null else "bad apk" },
            installer = null,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )

        manager.checkForUpdates()
        val available = awaitState(manager) { it is UpdateState.Available }
        assertEquals("0.2.0", (available as UpdateState.Available).release.version)

        manager.downloadUpdate()
        val downloaded = awaitState(manager) { it is UpdateState.Downloaded }
        assertEquals("0.2.0", (downloaded as UpdateState.Downloaded).release.version)
        assertTrue(File(dir, UpdateConfig.UPDATE_FILE).isFile)
        assertFalse(File(dir, "${UpdateConfig.UPDATE_FILE}.part").exists())
    }

    @Test
    fun managerDeletesFileAndReportsErrorWhenVerificationFails() {
        val payload = "bad-apk".toByteArray()
        server.enqueue(MockResponse().setBody(releaseJson("0.2.0", payload.size.toLong())))
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))
        val dir = tempFolder.newFolder("manager-verify-fail")
        val client = UpdateClient(proxiedClient(), UpdateConfig.LATEST_RELEASE_API)
        val manager = UpdateManager(
            currentVersion = "0.1.0",
            client = client,
            downloadsDir = dir,
            verifyApk = { _, _ -> "签名不一致" },
            installer = null,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )

        manager.checkForUpdates()
        awaitState(manager) { it is UpdateState.Available }
        manager.downloadUpdate()
        val error = awaitState(manager) { it is UpdateState.Error }

        assertTrue((error as UpdateState.Error).message.contains("安装包校验失败"))
        assertEquals("0.2.0", error.release?.version)
        assertFalse(File(dir, UpdateConfig.UPDATE_FILE).exists())
        assertFalse(File(dir, "${UpdateConfig.UPDATE_FILE}.part").exists())
    }

    @Test
    fun managerReportsUpToDateWhenReleaseMatchesCurrent() {
        server.enqueue(MockResponse().setBody(releaseJson("0.1.0", 10)))
        val manager = UpdateManager(
            currentVersion = "0.1.0",
            client = UpdateClient(proxiedClient(), UpdateConfig.LATEST_RELEASE_API),
            downloadsDir = tempFolder.newFolder("manager-uptodate"),
            verifyApk = { _, _ -> null },
            installer = null,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )

        manager.checkForUpdates()
        val state = awaitState(manager) { it is UpdateState.UpToDate }

        assertEquals("0.1.0", (state as UpdateState.UpToDate).latestVersion)
    }

    private fun testRelease(size: Long) = ReleaseInfo(
        tagName = "v0.2.0",
        version = "0.2.0",
        title = "DroidCue v0.2.0",
        notes = "Fixes",
        htmlUrl = "https://github.com/x177plus/DroidCue/releases/tag/v0.2.0",
        asset = UpdateAsset(
            name = "app-release.apk",
            downloadUrl = "https://github.com/x177plus/DroidCue/releases/download/v0.2.0/app-release.apk",
            sizeBytes = size,
        ),
    )

    private fun awaitState(manager: UpdateManager, timeoutMs: Long = 5_000, predicate: (UpdateState) -> Boolean): UpdateState {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val current = manager.state.value
            if (predicate(current)) return current
            Thread.sleep(10)
        }
        throw AssertionError("Timed out waiting for update state; last=${manager.state.value}")
    }
}
