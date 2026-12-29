package dev.droidcue.app.voice

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

data class ModelFileSpec(
    val relativePath: String,
    val bytes: Long,
    val sha256: String,
    val url: String,
)

object SpeechModels {
    const val DIR_NAME = "speech_models"
    const val STREAMING_DIR = "streaming-ctc-zh"
    const val PARAFORMER_DIR = "paraformer-zh-small"
    const val STREAMING_MODEL = "$STREAMING_DIR/model.int8.onnx"
    const val STREAMING_TOKENS = "$STREAMING_DIR/tokens.txt"
    const val STREAMING_BBPE = "$STREAMING_DIR/bbpe.model"
    const val PARAFORMER_MODEL = "$PARAFORMER_DIR/model.int8.onnx"
    const val PARAFORMER_TOKENS = "$PARAFORMER_DIR/tokens.txt"

    private const val STREAMING_BASE =
        "https://hf-mirror.com/csukuangfj/sherpa-onnx-streaming-zipformer-small-ctc-zh-int8-2025-04-01/resolve/main"
    private const val PARAFORMER_BASE =
        "https://hf-mirror.com/csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09/resolve/main"

    val FILES: List<ModelFileSpec> = listOf(
        ModelFileSpec(
            relativePath = STREAMING_MODEL,
            bytes = 26_342_340L,
            sha256 = "68c9c943840f7d9cf3e8a4970ba50f404feb5277f611fa82b7e72267786fa84a",
            url = "$STREAMING_BASE/model.int8.onnx",
        ),
        ModelFileSpec(
            relativePath = STREAMING_TOKENS,
            bytes = 13_366L,
            sha256 = "6fed8c6c248516f38e7faa19404b57413e8ce259f1cbc1fa4aebc86eac32fdfd",
            url = "$STREAMING_BASE/tokens.txt",
        ),
        ModelFileSpec(
            relativePath = STREAMING_BBPE,
            bytes = 255_180L,
            sha256 = "503204e0690eff065e30d0e01898c9ab06d0e6dc376a741eb6846198f95b2f82",
            url = "$STREAMING_BASE/bbpe.model",
        ),
        ModelFileSpec(
            relativePath = PARAFORMER_MODEL,
            bytes = 81_828_675L,
            sha256 = "3ef6c19369b912f7caf3cef8e545c5ccd1a33d9d7ec792a46668dc41c4b229ec",
            url = "$PARAFORMER_BASE/model.int8.onnx",
        ),
        ModelFileSpec(
            relativePath = PARAFORMER_TOKENS,
            bytes = 75_352L,
            sha256 = "4b2d964e18b9cf139b473003b6698fb2ed9a2a5ec55b93daa677b28f578897aa",
            url = "$PARAFORMER_BASE/tokens.txt",
        ),
    )
}

class ModelDownloadException(message: String) : Exception(message)

private class RetryableHttpException(val statusCode: Int) : IOException("HTTP $statusCode")

/**
 * Pure-JVM downloader: streams each model file to `<file>.part`, verifies size + SHA-256, then
 * atomically renames into place. Safe to cancel from any thread.
 */
class SpeechModelDownloader(
    private val root: File,
    private val client: OkHttpClient,
    private val specs: List<ModelFileSpec> = SpeechModels.FILES,
    private val maxRetriesPerFile: Int = 1,
) {
    data class Progress(
        val fileIndex: Int,
        val totalFiles: Int,
        val bytesDone: Long,
        val bytesTotal: Long,
    )

    @Volatile
    private var cancelled = false

    @Volatile
    private var activeCall: Call? = null

    val totalBytes: Long = specs.sumOf { it.bytes }

    fun isReady(): Boolean = isReady(root, specs)

    fun delete() {
        if (root.exists()) root.deleteRecursively()
    }

    fun cancel() {
        cancelled = true
        activeCall?.cancel()
    }

    fun download(onProgress: (Progress) -> Unit = {}) {
        cancelled = false
        activeCall = null
        val totalFiles = specs.size
        val grandTotal = totalBytes
        var doneBytes = 0L
        specs.forEachIndexed { index, spec ->
            checkNotCancelled()
            val target = File(root, spec.relativePath)
            if (target.isFile && target.length() == spec.bytes) {
                doneBytes += spec.bytes
                onProgress(Progress(index + 1, totalFiles, doneBytes, grandTotal))
                return@forEachIndexed
            }
            downloadFile(spec, index + 1, totalFiles, doneBytes, grandTotal, onProgress)
            doneBytes += spec.bytes
            onProgress(Progress(index + 1, totalFiles, doneBytes, grandTotal))
        }
        if (!isReady()) throw ModelDownloadException("模型文件不完整，请重试下载")
    }

    private fun downloadFile(
        spec: ModelFileSpec,
        fileIndex: Int,
        totalFiles: Int,
        baseBytes: Long,
        totalBytes: Long,
        onProgress: (Progress) -> Unit,
    ) {
        val target = File(root, spec.relativePath)
        val part = File(target.parentFile, "${target.name}.part")
        var lastError: String? = null
        var attempt = 0
        while (attempt <= maxRetriesPerFile) {
            checkNotCancelled()
            target.parentFile?.mkdirs()
            part.delete()
            try {
                fetchToPart(spec, part, fileIndex, totalFiles, baseBytes, totalBytes, onProgress)
                verifyPart(spec, part)
                commit(part, target)
                return
            } catch (e: CancellationException) {
                part.delete()
                throw e
            } catch (e: ModelDownloadException) {
                part.delete()
                throw e
            } catch (e: IOException) {
                part.delete()
                if (cancelled) throw CancellationException("下载已取消")
                lastError = when (e) {
                    is RetryableHttpException -> "模型服务器暂时不可用（HTTP ${e.statusCode}），请稍后重试"
                    else -> "网络连接失败，请检查网络后重试（${e.message ?: "连接中断"}）"
                }
                if (attempt >= maxRetriesPerFile) {
                    throw ModelDownloadException(lastError ?: "网络连接失败，请检查网络后重试")
                }
            } finally {
                activeCall = null
            }
            attempt++
        }
        throw ModelDownloadException(lastError ?: "模型下载失败，请重试")
    }

    private fun fetchToPart(
        spec: ModelFileSpec,
        part: File,
        fileIndex: Int,
        totalFiles: Int,
        baseBytes: Long,
        totalBytes: Long,
        onProgress: (Progress) -> Unit,
    ) {
        val call = client.newCall(Request.Builder().url(spec.url).get().build())
        activeCall = call
        checkNotCancelled()
        call.execute().use { response ->
            if (!response.isSuccessful) {
                val code = response.code
                if (code >= 500) throw RetryableHttpException(code)
                throw ModelDownloadException("下载模型失败（HTTP $code）：${spec.relativePath}")
            }
            val body = response.body
                ?: throw ModelDownloadException("下载模型失败：服务器未返回内容（${spec.relativePath}）")
            val digest = MessageDigest.getInstance("SHA-256")
            var fileBytes = 0L
            FileOutputStream(part).use { out ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        checkNotCancelled()
                        val read = input.read(buffer)
                        if (read == -1) break
                        if (read == 0) continue
                        fileBytes += read
                        if (fileBytes > spec.bytes) {
                            throw ModelDownloadException(
                                "文件字节数不符：期望 ${spec.bytes} 字节，实际超过期望大小（${spec.relativePath}）"
                            )
                        }
                        digest.update(buffer, 0, read)
                        out.write(buffer, 0, read)
                        onProgress(Progress(fileIndex, totalFiles, baseBytes + fileBytes, totalBytes))
                    }
                }
            }
            if (fileBytes != spec.bytes) {
                throw ModelDownloadException(
                    "文件字节数不符：期望 ${spec.bytes} 字节，实际 $fileBytes 字节（${spec.relativePath}）"
                )
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actual.equals(spec.sha256, ignoreCase = true)) {
                throw ModelDownloadException("SHA-256 校验失败（${spec.relativePath}），请重试下载")
            }
        }
    }

    private fun verifyPart(spec: ModelFileSpec, part: File) {
        if (!part.isFile || part.length() != spec.bytes) {
            throw ModelDownloadException(
                "文件字节数不符：期望 ${spec.bytes} 字节，实际 ${if (part.isFile) part.length() else 0} 字节（${spec.relativePath}）"
            )
        }
    }

    private fun commit(part: File, target: File) {
        target.parentFile?.mkdirs()
        if (target.exists()) target.delete()
        if (part.renameTo(target)) return
        val moved = runCatching {
            Files.move(
                part.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        }.recoverCatching {
            Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }.isSuccess
        if (!moved || !target.isFile) {
            part.delete()
            throw ModelDownloadException("无法保存模型文件：${target.name}")
        }
    }

    private fun checkNotCancelled() {
        if (cancelled) throw CancellationException("下载已取消")
    }

    companion object {
        fun isReady(root: File, specs: List<ModelFileSpec>): Boolean = specs.all { spec ->
            val file = File(root, spec.relativePath)
            file.isFile && file.length() == spec.bytes
        }
    }
}

sealed interface SpeechModelState {
    data object Absent : SpeechModelState
    data class Downloading(
        val fileIndex: Int,
        val totalFiles: Int,
        val bytesDone: Long,
        val bytesTotal: Long,
    ) : SpeechModelState
    data object Ready : SpeechModelState
    data class Failed(val message: String) : SpeechModelState
}

class SpeechModelManager internal constructor(
    val directory: File,
    private val client: OkHttpClient,
    private val specs: List<ModelFileSpec>,
    private val scope: CoroutineScope,
) {
    constructor(context: Context) : this(
        directory = File(context.applicationContext.filesDir, SpeechModels.DIR_NAME),
        client = defaultClient(),
        specs = SpeechModels.FILES,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    )

    private var generation = 0
    private var downloader: SpeechModelDownloader? = null
    private var downloadJob: Job? = null

    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<SpeechModelState> = _state.asStateFlow()

    fun modelFile(relativePath: String): File = File(directory, relativePath)

    fun isReady(): Boolean = SpeechModelDownloader.isReady(directory, specs)

    fun download() {
        if (downloadJob?.isActive == true) return
        val gen = ++generation
        val active = SpeechModelDownloader(directory, client, specs)
        downloader = active
        val totalBytes = active.totalBytes
        _state.value = SpeechModelState.Downloading(
            fileIndex = 1,
            totalFiles = specs.size,
            bytesDone = existingBytes(),
            bytesTotal = totalBytes,
        )
        downloadJob = scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    active.download { progress ->
                        if (gen == generation) {
                            _state.value = SpeechModelState.Downloading(
                                fileIndex = progress.fileIndex,
                                totalFiles = progress.totalFiles,
                                bytesDone = progress.bytesDone,
                                bytesTotal = progress.bytesTotal,
                            )
                        }
                    }
                }
            }
            if (gen != generation) return@launch
            result.fold(
                onSuccess = { _state.value = SpeechModelState.Ready },
                onFailure = { error ->
                    if (error is CancellationException) {
                        _state.value = initialState()
                    } else {
                        _state.value = SpeechModelState.Failed(
                            error.message?.takeIf { it.isNotBlank() } ?: "模型下载失败，请检查网络后重试"
                        )
                    }
                },
            )
            if (downloader === active) downloader = null
            downloadJob = null
        }
    }

    fun cancel() {
        generation++
        downloader?.cancel()
        downloader = null
        val job = downloadJob
        downloadJob = null
        job?.cancel()
        _state.value = initialState()
    }

    fun delete() {
        val activeJob = downloadJob
        cancel()
        directory.deleteRecursively()
        _state.value = SpeechModelState.Absent
        if (activeJob != null && !activeJob.isCompleted) {
            scope.launch {
                activeJob.join()
                directory.deleteRecursively()
            }
        }
    }

    private fun initialState(): SpeechModelState =
        if (isReady()) SpeechModelState.Ready else SpeechModelState.Absent

    private fun existingBytes(): Long = specs.sumOf { spec ->
        val file = File(directory, spec.relativePath)
        if (file.isFile && file.length() == spec.bytes) spec.bytes else 0L
    }

    companion object {
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
