package dev.droidcue.app

import dev.droidcue.app.update.LatestReleaseCheck
import dev.droidcue.app.update.UpdateAsset
import dev.droidcue.app.update.UpdateConfig
import dev.droidcue.app.update.UpdateReleasePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateReleasePolicyTest {
    @Test
    fun comparesVersionsNumericallyAndSupportsVPrefix() {
        assertEquals(0, UpdateReleasePolicy.compareVersions("0.1.0", "v0.1.0"))
        assertEquals(0, UpdateReleasePolicy.compareVersions("1.0", "1.0.0"))
        assertTrue((UpdateReleasePolicy.compareVersions("0.10.0", "0.9.9") ?: 0) > 0)
        assertTrue((UpdateReleasePolicy.compareVersions("0.2.0", "0.1.9") ?: 0) > 0)
        assertTrue((UpdateReleasePolicy.compareVersions("0.2.0-beta.2", "0.2.0-beta.10") ?: 0) < 0)
        assertTrue((UpdateReleasePolicy.compareVersions("0.2.0", "0.2.0-beta.1") ?: 0) > 0)
        assertNull(UpdateReleasePolicy.compareVersions("not-a-version", "0.1.0"))
    }

    @Test
    fun parsesNewerReleaseAndPrefersAppReleaseApk() {
        val json = """
            {
              "tag_name": "v0.2.0",
              "name": "DroidCue v0.2.0",
              "body": "## Notes\n- Fix update flow",
              "html_url": "https://github.com/x177plus/DroidCue/releases/tag/v0.2.0",
              "assets": [
                {"name": "checksums.txt", "browser_download_url": "https://github.com/x177plus/DroidCue/releases/download/v0.2.0/checksums.txt", "size": 100},
                {"name": "droidcue-other.apk", "browser_download_url": "https://github.com/x177plus/DroidCue/releases/download/v0.2.0/droidcue-other.apk", "size": 20},
                {"name": "app-release.apk", "browser_download_url": "https://github.com/x177plus/DroidCue/releases/download/v0.2.0/app-release.apk", "size": 12345}
              ]
            }
        """.trimIndent()

        val result = UpdateReleasePolicy.checkLatestRelease(json, "0.1.0")

        assertTrue(result is LatestReleaseCheck.UpdateAvailable)
        val release = (result as LatestReleaseCheck.UpdateAvailable).release
        assertEquals("0.2.0", release.version)
        assertEquals("v0.2.0", release.tagName)
        assertEquals("DroidCue v0.2.0", release.title)
        assertEquals("## Notes\n- Fix update flow", release.notes)
        assertEquals("app-release.apk", release.asset.name)
        assertEquals(12345L, release.asset.sizeBytes)
        assertEquals("https://github.com/x177plus/DroidCue/releases/tag/v0.2.0", release.htmlUrl)
    }

    @Test
    fun sameOrOlderReleaseIsUpToDateWithoutNeedingAnAsset() {
        val same = UpdateReleasePolicy.checkLatestRelease(
            """{"tag_name":"v0.1.0","assets":[]}""",
            "0.1.0",
        )
        assertTrue(same is LatestReleaseCheck.UpToDate)
        assertEquals("0.1.0", (same as LatestReleaseCheck.UpToDate).latestVersion)

        val older = UpdateReleasePolicy.checkLatestRelease(
            """{"tag_name":"v0.0.9","assets":[]}""",
            "0.1.0",
        )
        assertTrue(older is LatestReleaseCheck.UpToDate)
    }

    @Test
    fun newerReleaseWithoutHttpsApkFailsClearly() {
        val noApk = UpdateReleasePolicy.checkLatestRelease(
            """{"tag_name":"v0.2.0","assets":[{"name":"notes.txt","browser_download_url":"https://example.com/notes.txt"}]}""",
            "0.1.0",
        )
        assertTrue(noApk is LatestReleaseCheck.Failure)
        assertEquals("该 Release 没有可下载的 APK 安装包", (noApk as LatestReleaseCheck.Failure).message)

        val insecure = UpdateReleasePolicy.checkLatestRelease(
            """{"tag_name":"v0.2.0","assets":[{"name":"app-release.apk","browser_download_url":"http://example.com/app.apk"}]}""",
            "0.1.0",
        )
        assertTrue(insecure is LatestReleaseCheck.Failure)
    }

    @Test
    fun malformedJsonAndInvalidTagsFailClearly() {
        assertTrue(UpdateReleasePolicy.checkLatestRelease("not json", "0.1.0") is LatestReleaseCheck.Failure)
        val invalidTag = UpdateReleasePolicy.checkLatestRelease(
            """{"tag_name":"release-latest"}""",
            "0.1.0",
        )
        assertTrue(invalidTag is LatestReleaseCheck.Failure)
        assertTrue((invalidTag as LatestReleaseCheck.Failure).message.contains("Release 版本号无法解析"))

        val invalidCurrent = UpdateReleasePolicy.checkLatestRelease(
            """{"tag_name":"v0.2.0"}""",
            "unknown",
        )
        assertTrue(invalidCurrent is LatestReleaseCheck.Failure)
        assertEquals("当前版本号无法解析", (invalidCurrent as LatestReleaseCheck.Failure).message)
    }

    @Test
    fun websiteAndDownloadUrlsFollowOrbDropSubpathFormat() {
        assertEquals("https://app.177.plus/DroidCue/", UpdateConfig.WEBSITE_URL)
        assertEquals("https://app.177.plus/DroidCue/?platform=android#download", UpdateConfig.ANDROID_DOWNLOAD_URL)
    }

    @Test
    fun chooseApkAssetFallsBackToAnyDroidCueApk() {
        val chosen = UpdateReleasePolicy.chooseApkAsset(
            listOf(
                UpdateAsset("a.apk", "https://example.com/a.apk", null),
                UpdateAsset("DroidCue.apk", "https://example.com/DroidCue.apk", 10),
            )
        )
        assertEquals("DroidCue.apk", chosen?.name)
        assertNull(UpdateReleasePolicy.chooseApkAsset(listOf(UpdateAsset("notes.txt", "https://example.com/notes.txt", null))))
    }
}
