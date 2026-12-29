package dev.droidcue.app

import dev.droidcue.app.perception.PpOcrPipeline
import dev.droidcue.app.perception.RecognizedText
import dev.droidcue.app.perception.RgbImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * JVM integration test against the real PP-OCRv6 Small ONNX models and reference screenshots.
 * Skipped unless DROIDCUE_OCR_MODELS_DIR and DROIDCUE_OCR_TEST_SHOTS point to the model pack/screenshots.
 */
class PpOcrEngineIntegrationTest {
    private val lightGt = listOf(
        "设置", "搜索设置项", "连接与共享", "WLAN", "已连接 DroidCue-5G", "蓝牙", "已关闭",
        "移动网络", "中国移动 5G", "显示与声音", "显示和亮度", "声音和振动", "通知和状态栏",
        "电池", "电量 82%", "存储", "已用 96.4 GB / 128 GB", "关于手机",
        "Honor CTR-AL20·Android 12", "Build 2026.12 · v1.2.3", "飞行模式", "热点", "截屏", "录屏",
    )

    private val darkGt = listOf(
        "23:07", "通知中心", "微信", "张伟: 晚上七点开会别忘了", "日历", "明天 10:00 项目评审·会议室 A",
        "短信", "验证码 482913，5 分钟内有效", "天气", "多云转晴 12°C ~ 21°C", "DroidCue",
        "自动化「每日签到」执行完成", "银行", "账户尾号 8866 消费 128.50 元", "地图",
        "距目的地还有 3.2 公里，预计 8 分钟", "系统更新", "发现新版本 12.0.0.180，点击下载",
    )

    @Test
    fun recognizesLightAndDarkReferenceScreenshots() {
        val modelsDirPath = System.getenv("DROIDCUE_OCR_MODELS_DIR")
        val shotsDirPath = System.getenv("DROIDCUE_OCR_TEST_SHOTS")
        assumeTrue("DROIDCUE_OCR_MODELS_DIR not set", !modelsDirPath.isNullOrBlank())
        assumeTrue("DROIDCUE_OCR_TEST_SHOTS not set", !shotsDirPath.isNullOrBlank())
        val modelsDir = File(modelsDirPath!!)
        val shotsDir = File(shotsDirPath!!)
        val det = File(modelsDir, "ppocrv6-small/det.onnx")
        val rec = File(modelsDir, "ppocrv6-small/rec.onnx")
        val dictFile = File(modelsDir, "ppocrv6_small_dict.txt")
        val lightShot = File(shotsDir, "shot_light.jpg")
        val darkShot = File(shotsDir, "shot_dark.jpg")
        assumeTrue("OCR model files missing under $modelsDir", det.isFile && rec.isFile && dictFile.isFile)
        assumeTrue("OCR reference screenshots missing under $shotsDir", lightShot.isFile && darkShot.isFile)

        val dict = dictFile.bufferedReader(Charsets.UTF_8).use { it.readLines() }
        assertEquals(18_708, dict.size)

        val pipeline: PpOcrPipeline = try {
            PpOcrPipeline(det.absolutePath, rec.absolutePath)
        } catch (e: LinkageError) {
            // Some JDKs bundle an older msvcp140.dll that ONNX Runtime's desktop native library rejects.
            // Surface it as an environment skip instead of a misleading model failure.
            assumeNoException("ONNX Runtime native library failed to load in this JVM", e)
            return
        }
        try {
            checkShot(pipeline, lightShot, dict, lightGt)
            checkShot(pipeline, darkShot, dict, darkGt)
        } finally {
            pipeline.close()
        }
    }

    private fun checkShot(pipeline: PpOcrPipeline, shot: File, dict: List<String>, gt: List<String>) {
        val decoded = decodeWithImageIo(shot)
        val width = decoded.width
        val height = decoded.height
        val rgb = RgbImage.fromArgb(width, height, decoded.argb)

        val started = System.nanoTime()
        val results = pipeline.recognize(rgb, dict)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        println("== ${shot.name}: ${results.size} boxes in ${elapsedMs} ms ==")
        results.forEach { item ->
            println(
                "  [${item.left},${item.top},${item.right},${item.bottom}] conf=${"%.3f".format(item.confidence)} ${item.text}"
            )
        }

        assertTrue("${shot.name}: no OCR results", results.isNotEmpty())
        for (item in results) {
            assertTrue("${shot.name}: confidence below 0.6 for ${item.text}", item.confidence >= 0.6f)
            assertTrue("${shot.name}: bounds out of image for ${item.text}", item.left >= 0 && item.top >= 0 && item.right <= width && item.bottom <= height)
            assertTrue("${shot.name}: empty bounds for ${item.text}", item.left < item.right && item.top < item.bottom)
            assertTrue("${shot.name}: noise char '${item.text}'", item.text.trim() != "Y" && item.text.trim() != "V")
            assertEquals("ocr", item.source)
        }

        val joined = normalize(results.joinToString("") { it.text })
        val missed = gt.filter { normalize(it) !in joined }
        assertTrue("${shot.name}: missed GT ${missed.joinToString(" | ")}", missed.isEmpty())
    }

    private data class Decoded(val width: Int, val height: Int, val argb: IntArray)

    /**
     * javax.imageio/java.desktop is not on the Android unit-test compile classpath, so decode via reflection.
     */
    private fun decodeWithImageIo(file: File): Decoded {
        val imageIo = Class.forName("javax.imageio.ImageIO")
        val image = imageIo.getMethod("read", File::class.java).invoke(null, file)
            ?: error("failed to decode ${file.name}")
        val cls = image.javaClass
        val width = cls.getMethod("getWidth").invoke(image) as Int
        val height = cls.getMethod("getHeight").invoke(image) as Int
        val argb = IntArray(width * height)
        cls.getMethod(
            "getRGB",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            IntArray::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        ).invoke(image, 0, 0, width, height, argb, 0, width)
        return Decoded(width, height, argb)
    }

    private fun normalize(text: String): String {
        val noSpace = buildString(text.length) {
            for (ch in text) {
                if (!ch.isWhitespace() && ch != '\u3000') append(ch)
            }
        }
        return noSpace
            .replace("°C", "℃")
            .replace("°c", "℃")
            .replace("：", ":")
            .replace("•", "·")
            .replace("‧", "·")
            .replace("・", "·")
            .replace("～", "~")
    }
}
