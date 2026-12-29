package dev.droidcue.app.perception

import android.content.Context
import dev.droidcue.app.voice.ModelFileSpec
import dev.droidcue.app.voice.SpeechModelDownloader
import dev.droidcue.app.voice.SpeechModelManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File

object OcrModels {
    const val DIR_NAME = "ocr_models"
    const val SMALL_DIR = "ppocrv6-small"
    const val DET_MODEL = "$SMALL_DIR/det.onnx"
    const val REC_MODEL = "$SMALL_DIR/rec.onnx"
    const val DICT_ASSET = "ocr/ppocrv6_small_dict.txt"

    private const val DET_URL =
        "https://hf-mirror.com/PaddlePaddle/PP-OCRv6_small_det_onnx/resolve/main/inference.onnx"
    private const val REC_URL =
        "https://hf-mirror.com/PaddlePaddle/PP-OCRv6_small_rec_onnx/resolve/main/inference.onnx"

    val FILES: List<ModelFileSpec> = listOf(
        ModelFileSpec(
            relativePath = DET_MODEL,
            bytes = 9_880_512L,
            sha256 = "d73e0058b7a8086bbd57f3d10b8bcd4ff95363f67e06e2762b5e814fe9c9410e",
            url = DET_URL,
        ),
        ModelFileSpec(
            relativePath = REC_MODEL,
            bytes = 21_159_378L,
            sha256 = "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634",
            url = REC_URL,
        ),
    )
}

sealed interface OcrModelState {
    data object Absent : OcrModelState
    data class Downloading(
        val fileIndex: Int,
        val totalFiles: Int,
        val bytesDone: Long,
        val bytesTotal: Long,
    ) : OcrModelState
    data object Ready : OcrModelState
    data class Failed(val message: String) : OcrModelState
}

class OcrModelManager internal constructor(
    val directory: File,
    private val client: OkHttpClient,
    private val specs: List<ModelFileSpec>,
    private val scope: CoroutineScope,
) {
    constructor(context: Context) : this(
        directory = File(context.applicationContext.filesDir, OcrModels.DIR_NAME),
        client = SpeechModelManager.defaultClient(),
        specs = OcrModels.FILES,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    )

    private var generation = 0
    private var downloader: SpeechModelDownloader? = null
    private var downloadJob: Job? = null

    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<OcrModelState> = _state.asStateFlow()

    fun modelFile(relativePath: String = OcrModels.DET_MODEL): File = File(directory, relativePath)

    fun isReady(): Boolean = SpeechModelDownloader.isReady(directory, specs)

    fun download() {
        if (downloadJob?.isActive == true) return
        val gen = ++generation
        val active = SpeechModelDownloader(directory, client, specs)
        downloader = active
        val totalBytes = active.totalBytes
        _state.value = OcrModelState.Downloading(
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
                            _state.value = OcrModelState.Downloading(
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
                onSuccess = { _state.value = OcrModelState.Ready },
                onFailure = { error ->
                    if (error is kotlinx.coroutines.CancellationException) {
                        _state.value = initialState()
                    } else {
                        _state.value = OcrModelState.Failed(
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
        _state.value = OcrModelState.Absent
        if (activeJob != null && !activeJob.isCompleted) {
            scope.launch {
                activeJob.join()
                directory.deleteRecursively()
            }
        }
    }

    private fun initialState(): OcrModelState =
        if (isReady()) OcrModelState.Ready else OcrModelState.Absent

    private fun existingBytes(): Long = specs.sumOf { spec ->
        val file = File(directory, spec.relativePath)
        if (file.isFile && file.length() == spec.bytes) spec.bytes else 0L
    }
}
