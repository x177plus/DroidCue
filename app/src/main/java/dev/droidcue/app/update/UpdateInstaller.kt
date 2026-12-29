package dev.droidcue.app.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

sealed interface UpdateInstallOutcome {
    data object Launched : UpdateInstallOutcome
    data object NeedsPermission : UpdateInstallOutcome
    data class Failure(val message: String) : UpdateInstallOutcome
}

/** Opens the system package installer for a verified APK through a FileProvider URI. */
class UpdateInstaller(private val context: Context) {
    private val appContext = context.applicationContext

    fun canRequestPackageInstalls(): Boolean =
        runCatching { appContext.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    fun install(file: File): UpdateInstallOutcome {
        if (!file.isFile || file.length() <= 0L) {
            return UpdateInstallOutcome.Failure("更新包不存在，请重新下载")
        }
        if (!canRequestPackageInstalls()) {
            return UpdateInstallOutcome.NeedsPermission
        }
        return try {
            val uri = FileProvider.getUriForFile(
                appContext,
                "${appContext.packageName}.fileprovider",
                file,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
            UpdateInstallOutcome.Launched
        } catch (e: Exception) {
            UpdateInstallOutcome.Failure("无法启动系统安装器：${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun openPermissionSettings(): Boolean {
        val packageUri = Uri.parse("package:${appContext.packageName}")
        val candidates = listOf(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, packageUri),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri),
        )
        for (intent in candidates) {
            val opened = runCatching {
                appContext.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
            if (opened) return true
        }
        return false
    }
}
