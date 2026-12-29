package dev.droidcue.app.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.security.MessageDigest

/** Verifies that a downloaded APK belongs to this app, matches the release version, and is signed by the same key. */
class AndroidApkVerifier(private val context: Context) {
    private val appContext = context.applicationContext

    fun verify(file: File, release: ReleaseInfo): String? {
        if (!file.isFile || file.length() <= 0L) return "APK 文件不存在或为空"
        val archive = runCatching { archivePackageInfo(file, PackageManager.GET_SIGNING_CERTIFICATES) }.getOrNull()
            ?: return "无法读取 APK 安装包"
        val installed = runCatching {
            appContext.packageManager.getPackageInfo(
                appContext.packageName,
                PackageManager.GET_SIGNING_CERTIFICATES,
            )
        }.getOrNull() ?: return "无法读取当前应用信息"
        if (archive.packageName != appContext.packageName) {
            return "APK 包名与当前应用不一致"
        }
        val archiveVersion = archive.versionName?.trim().orEmpty()
        if (archiveVersion.isEmpty() || UpdateReleasePolicy.compareVersions(archiveVersion, release.version) != 0) {
            return "APK 版本号与 Release 不一致（APK: ${archiveVersion.ifEmpty { "未知" }} / Release: ${release.version}）"
        }
        val installedVersion = installed.versionName?.trim().orEmpty()
        val versionComparison = UpdateReleasePolicy.compareVersions(archiveVersion, installedVersion)
        val newerByName = versionComparison != null && versionComparison > 0
        if (archive.longVersionCode < installed.longVersionCode) {
            return "APK 的 versionCode 低于当前应用，无法覆盖安装"
        }
        if (!newerByName && archive.longVersionCode <= installed.longVersionCode) {
            return "APK 版本不高于当前版本"
        }
        val archiveSigners = signerDigests(archive)
        val installedSigners = signerDigests(installed)
        if (archiveSigners.isNullOrEmpty() || installedSigners.isNullOrEmpty()) {
            return "无法验证 APK 签名"
        }
        if (!archiveSigners.all { it in installedSigners }) {
            return "APK 签名与当前应用不一致"
        }
        return null
    }

    private fun archivePackageInfo(file: File, flags: Int): PackageInfo? {
        val pm = appContext.packageManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(file.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(file.absolutePath, flags)
        }
    }

    private fun signerDigests(info: PackageInfo): Set<String>? {
        val signing = info.signingInfo ?: return null
        val signers = if (signing.hasMultipleSigners()) {
            signing.apkContentsSigners
        } else {
            signing.signingCertificateHistory
        }
        if (signers.isNullOrEmpty()) return null
        val digest = MessageDigest.getInstance("SHA-256")
        return signers.mapNotNull { signature ->
            runCatching {
                digest.reset()
                digest.digest(signature.toByteArray()).joinToString("") { byte ->
                    "%02x".format(byte.toInt() and 0xff)
                }
            }.getOrNull()
        }.toSet()
    }
}
