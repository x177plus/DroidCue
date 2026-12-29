package dev.droidcue.app.update

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val latestVersion: String) : UpdateState
    data class Available(val release: ReleaseInfo) : UpdateState
    data class Downloading(
        val release: ReleaseInfo,
        val bytesDone: Long,
        val bytesTotal: Long,
    ) : UpdateState
    data class Downloaded(val release: ReleaseInfo) : UpdateState
    data class Error(
        val message: String,
        val release: ReleaseInfo? = null,
    ) : UpdateState
}

/**
 * App update state machine pointing at GitHub Releases (x177plus/DroidCue).
 * Keeps download state in memory for the process lifetime so navigating away from Settings
 * does not lose an in-progress or completed download.
 */
class UpdateManager internal constructor(
    val currentVersion: String,
    private val client: UpdateClient,
    private val downloadsDir: File,
    private val verifyApk: (File, ReleaseInfo) -> String?,
    private val installer: UpdateInstaller?,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private var activeJob: Job? = null
    private var generation = 0L
    private var downloadedFile: File? = null
    private var pendingInstallFile: File? = null
    private var pendingRelease: ReleaseInfo? = null

    fun checkForUpdates() {
        if (activeJob?.isActive == true) return
        val gen = ++generation
        downloadedFile = null
        pendingInstallFile = null
        pendingRelease = null
        _state.value = UpdateState.Checking
        activeJob = scope.launch {
            val result = try {
                client.fetchLatestRelease(currentVersion)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LatestReleaseCheck.Failure("检查更新失败：${e.message ?: e.javaClass.simpleName}")
            }
            if (gen != generation) return@launch
            _state.value = when (result) {
                is LatestReleaseCheck.UpdateAvailable -> UpdateState.Available(result.release)
                is LatestReleaseCheck.UpToDate -> UpdateState.UpToDate(result.latestVersion)
                is LatestReleaseCheck.Failure -> UpdateState.Error(result.message)
            }
        }
    }

    fun downloadUpdate() {
        if (activeJob?.isActive == true) return
        val release = when (val current = _state.value) {
            is UpdateState.Available -> current.release
            is UpdateState.Downloaded -> current.release
            is UpdateState.Error -> current.release
            else -> null
        } ?: return
        val gen = ++generation
        downloadedFile = null
        pendingInstallFile = null
        pendingRelease = release
        val target = File(downloadsDir, UpdateConfig.UPDATE_FILE)
        val initialTotal = release.asset.sizeBytes?.takeIf { it > 0L } ?: 0L
        _state.value = UpdateState.Downloading(release, 0L, initialTotal)
        activeJob = scope.launch {
            val result = try {
                client.downloadApk(release, target) { done, total ->
                    if (gen == generation && _state.value is UpdateState.Downloading) {
                        _state.value = UpdateState.Downloading(release, done, total)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UpdateDownloadResult.Failure("下载更新失败：${e.message ?: e.javaClass.simpleName}")
            }
            if (gen != generation) return@launch
            when (result) {
                is UpdateDownloadResult.Failure -> {
                    _state.value = UpdateState.Error(result.message, release)
                }
                UpdateDownloadResult.Success -> {
                    val verifyError = try {
                        verifyApk(target, release)
                    } catch (e: Exception) {
                        "APK 校验异常：${e.message ?: e.javaClass.simpleName}"
                    }
                    if (verifyError != null) {
                        target.delete()
                        _state.value = UpdateState.Error("安装包校验失败：$verifyError", release)
                    } else {
                        downloadedFile = target
                        _state.value = UpdateState.Downloaded(release)
                    }
                }
            }
        }
    }

    fun installDownloaded(): UpdateInstallOutcome {
        val file = downloadedFile
        val release = when (val current = _state.value) {
            is UpdateState.Downloaded -> current.release
            else -> null
        }
        if (file == null || release == null || !file.isFile) {
            return UpdateInstallOutcome.Failure("更新包不存在，请重新下载")
        }
        val activeInstaller = installer
            ?: return UpdateInstallOutcome.Failure("当前环境无法安装更新")
        val outcome = activeInstaller.install(file)
        if (outcome is UpdateInstallOutcome.NeedsPermission) {
            pendingInstallFile = file
            pendingRelease = release
            if (!activeInstaller.openPermissionSettings()) {
                pendingInstallFile = null
                return UpdateInstallOutcome.Failure("无法打开安装权限设置")
            }
        }
        return outcome
    }

    /** Called when MainActivity resumes (for example after granting install permission). */
    fun onAppResumed() {
        val file = pendingInstallFile ?: return
        val activeInstaller = installer ?: return
        if (!activeInstaller.canRequestPackageInstalls()) return
        pendingInstallFile = null
        when (val outcome = activeInstaller.install(file)) {
            is UpdateInstallOutcome.Launched -> Unit
            is UpdateInstallOutcome.NeedsPermission -> pendingInstallFile = file
            is UpdateInstallOutcome.Failure -> {
                _state.value = UpdateState.Error(outcome.message, pendingRelease)
            }
        }
    }

    companion object {
        fun create(context: Context): UpdateManager {
            val appContext = context.applicationContext
            val info = runCatching {
                appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            }.getOrNull()
            val currentVersion = info?.versionName?.trim()?.takeIf { it.isNotEmpty() } ?: "0.0.0"
            val verifier = AndroidApkVerifier(appContext)
            return UpdateManager(
                currentVersion = currentVersion,
                client = UpdateClient(UpdateClient.defaultClient()),
                downloadsDir = File(appContext.cacheDir, UpdateConfig.UPDATE_DIR),
                verifyApk = { file, release -> verifier.verify(file, release) },
                installer = UpdateInstaller(appContext),
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            )
        }
    }
}
