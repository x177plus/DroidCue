package dev.droidcue.app

import dev.droidcue.app.voice.ModelFileSpec
import dev.droidcue.app.voice.SpeechModelDownloader
import dev.droidcue.app.voice.SpeechModelManager
import dev.droidcue.app.voice.SpeechModelState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class SpeechModelDownloaderTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun downloadsAllFilesVerifiesHashReportsProgressAndLeavesNoPartFiles() {
        val root = tempFolder.newFolder("models")
        val streaming = "streaming-model-payload".toByteArray()
        val paraformer = "paraformer-tokens-payload".toByteArray()
        server.enqueue(MockResponse().setBody(Buffer().write(streaming)))
        server.enqueue(MockResponse().setBody(Buffer().write(paraformer)))
        val specs = listOf(
            spec("streaming-ctc-zh/model.int8.onnx", streaming),
            spec("paraformer-zh-small/tokens.txt", paraformer),
        )
        val downloader = SpeechModelDownloader(root, client, specs)
        val progress = mutableListOf<SpeechModelDownloader.Progress>()

        downloader.download { progress += it }

        assertTrue(downloader.isReady())
        assertEquals(streaming.toList(), File(root, "streaming-ctc-zh/model.int8.onnx").readBytes().toList())
        assertEquals(paraformer.toList(), File(root, "paraformer-zh-small/tokens.txt").readBytes().toList())
        assertTrue(root.walkTopDown().none { it.name.endsWith(".part") })
        assertTrue(progress.isNotEmpty())
        assertEquals(2, progress.last().fileIndex)
        assertEquals(2, progress.last().totalFiles)
        assertEquals(specs.sumOf { it.bytes }, progress.last().bytesDone)
        assertEquals(specs.sumOf { it.bytes }, progress.last().bytesTotal)
        assertTrue(progress.zipWithNext().all { (a, b) -> b.bytesDone >= a.bytesDone && b.fileIndex >= a.fileIndex })
        assertEquals(2, server.requestCount)
    }

    @Test
    fun skipsAlreadyDownloadedValidFile() {
        val root = tempFolder.newFolder("models-skip")
        val kept = "already-there".toByteArray()
        val missing = "needs-download".toByteArray()
        val keptFile = File(root, "streaming-ctc-zh/bbpe.model")
        keptFile.parentFile?.mkdirs()
        keptFile.writeBytes(kept)
        server.enqueue(MockResponse().setBody(Buffer().write(missing)))
        val specs = listOf(
            spec("streaming-ctc-zh/bbpe.model", kept),
            spec("paraformer-zh-small/tokens.txt", missing),
        )
        val downloader = SpeechModelDownloader(root, client, specs)
        val progress = mutableListOf<SpeechModelDownloader.Progress>()

        downloader.download { progress += it }

        assertTrue(downloader.isReady())
        assertEquals(1, server.requestCount)
        assertEquals("/paraformer-zh-small/tokens.txt", server.takeRequest().path)
        assertEquals(kept.toList(), keptFile.readBytes().toList())
        assertEquals(missing.toList(), File(root, "paraformer-zh-small/tokens.txt").readBytes().toList())
        assertEquals(specs.sumOf { it.bytes }, progress.last().bytesDone)
        assertEquals(2, progress.last().fileIndex)
    }

    @Test
    fun retriesOnceAndSucceedsAfterServerError() {
        val root = tempFolder.newFolder("models-retry")
        val payload = "retry-payload".toByteArray()
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))
        val specs = listOf(spec("model.bin", payload))
        val downloader = SpeechModelDownloader(root, client, specs)

        downloader.download()

        assertTrue(downloader.isReady())
        assertEquals(2, server.requestCount)
        assertEquals(payload.toList(), File(root, "model.bin").readBytes().toList())
        assertTrue(root.walkTopDown().none { it.name.endsWith(".part") })
    }

    @Test
    fun sha256MismatchFailsCleansPartAndIsNotReady() {
        val root = tempFolder.newFolder("models-sha")
        val payload = "model-bytes-for-hash-check".toByteArray()
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))
        val badSpec = spec("streaming-ctc-zh/model.int8.onnx", payload, sha = "0".repeat(64))
        val manager = manager(root, listOf(badSpec))

        manager.download()
        val state = awaitSettled(manager)

        assertTrue(state is SpeechModelState.Failed)
        assertTrue((state as SpeechModelState.Failed).message.contains("SHA-256"))
        assertFalse(manager.isReady())
        assertFalse(File(root, "streaming-ctc-zh/model.int8.onnx").exists())
        assertTrue(root.walkTopDown().none { it.name.endsWith(".part") })
    }

    @Test
    fun http404FailsWithReadableError() {
        val root = tempFolder.newFolder("models-404")
        server.enqueue(MockResponse().setResponseCode(404))
        val manager = manager(root, listOf(spec("missing.bin", "payload".toByteArray())))

        manager.download()
        val state = awaitSettled(manager)

        assertTrue(state is SpeechModelState.Failed)
        assertTrue((state as SpeechModelState.Failed).message.contains("HTTP 404"))
        assertFalse(manager.isReady())
        assertTrue(root.walkTopDown().none { it.name.endsWith(".part") })
        assertEquals(1, server.requestCount)
    }

    @Test
    fun byteCountMismatchFails() {
        val root = tempFolder.newFolder("models-size")
        val expected = "this-is-the-expected-payload".toByteArray()
        val served = "short".toByteArray()
        server.enqueue(MockResponse().setBody(Buffer().write(served)))
        val manager = manager(root, listOf(spec("paraformer-zh-small/model.int8.onnx", expected)))

        manager.download()
        val state = awaitSettled(manager)

        assertTrue(state is SpeechModelState.Failed)
        assertTrue((state as SpeechModelState.Failed).message.contains("字节数"))
        assertFalse(manager.isReady())
        assertTrue(root.walkTopDown().none { it.name.endsWith(".part") })
    }

    @Test
    fun cancelStopsDownloadAndCleansPartFiles() {
        val root = tempFolder.newFolder("models-cancel")
        val payload = ByteArray(512 * 1024) { (it % 251).toByte() }
        server.enqueue(
            MockResponse()
                .setBody(Buffer().write(payload))
                .throttleBody(16 * 1024, 50, TimeUnit.MILLISECONDS)
        )
        val manager = manager(root, listOf(spec("streaming-ctc-zh/model.int8.onnx", payload)))

        manager.download()
        awaitCondition {
            val state = manager.state.value
            state is SpeechModelState.Downloading && state.bytesDone > 0L
        }
        manager.cancel()
        awaitCondition {
            root.walkTopDown().none { it.name.endsWith(".part") } &&
                root.walkTopDown().none { it.isFile }
        }

        assertEquals(SpeechModelState.Absent, manager.state.value)
        assertFalse(manager.isReady())
    }

    @Test
    fun deleteRemovesDirectoryAndIsNotReady() {
        val root = tempFolder.newFolder("models-delete")
        val payload = "ready-payload".toByteArray()
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))
        val manager = manager(root, listOf(spec("streaming-ctc-zh/tokens.txt", payload)))

        manager.download()
        assertEquals(SpeechModelState.Ready, awaitSettled(manager))
        assertTrue(manager.isReady())

        manager.delete()

        assertFalse(manager.isReady())
        assertEquals(SpeechModelState.Absent, manager.state.value)
        assertFalse(root.exists())
    }

    private fun spec(
        relativePath: String,
        payload: ByteArray,
        sha: String = sha256(payload),
    ): ModelFileSpec = ModelFileSpec(
        relativePath = relativePath,
        bytes = payload.size.toLong(),
        sha256 = sha,
        url = server.url("/$relativePath").toString(),
    )

    private fun manager(root: File, specs: List<ModelFileSpec>): SpeechModelManager =
        SpeechModelManager(
            directory = root,
            client = client,
            specs = specs,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )

    private fun awaitSettled(manager: SpeechModelManager, timeoutMs: Long = 5_000): SpeechModelState {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            val state = manager.state.value
            if (state !is SpeechModelState.Downloading) return state
            Thread.sleep(10)
        }
        return manager.state.value
    }

    private fun awaitCondition(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
