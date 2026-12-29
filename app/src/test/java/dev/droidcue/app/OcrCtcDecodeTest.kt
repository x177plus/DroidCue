package dev.droidcue.app

import dev.droidcue.app.perception.OcrCtcDecode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class OcrCtcDecodeTest {
    private fun rows(classes: Int, vararg rowValues: FloatArray): FloatArray {
        val out = FloatArray(rowValues.size * classes)
        rowValues.forEachIndexed { t, row ->
            row.copyInto(out, t * classes)
        }
        return out
    }

    private fun row(classes: Int, vararg pairs: Pair<Int, Float>): FloatArray {
        val r = FloatArray(classes)
        pairs.forEach { (index, value) -> r[index] = value }
        return r
    }

    @Test
    fun skipsBlankCollapsesRepeatsAndMapsDictPlusSpace() {
        // dict = ["a", "b"], chars = dict + " " = ["a", "b", " "]; classes = 1 blank + 3 chars.
        val dict = listOf("a", "b")
        val chars = dict + " "
        val classes = 4
        val probs = rows(
            classes,
            row(classes, 0 to 0.9f, 1 to 0.03f, 2 to 0.03f, 3 to 0.04f), // blank
            row(classes, 0 to 0.05f, 1 to 0.9f, 2 to 0.03f, 3 to 0.02f), // a
            row(classes, 0 to 0.05f, 1 to 0.9f, 2 to 0.03f, 3 to 0.02f), // a repeat (collapsed)
            row(classes, 0 to 0.9f, 1 to 0.05f, 2 to 0.03f, 3 to 0.02f), // blank
            row(classes, 0 to 0.05f, 1 to 0.02f, 2 to 0.9f, 3 to 0.03f), // b
            row(classes, 0 to 0.05f, 1 to 0.02f, 2 to 0.03f, 3 to 0.9f), // space (index 3 -> chars[2])
            row(classes, 0 to 0.05f, 1 to 0.02f, 2 to 0.03f, 3 to 0.9f), // space repeat
        )
        val result = OcrCtcDecode.decode(probs, 7, classes, chars)
        assertNotNull(result)
        assertEquals("ab ", result!!.text)
        assertEquals(0.9f, result.confidence, 1e-4f)
    }

    @Test
    fun repeatedCharSeparatedByBlankIsKeptTwice() {
        val chars = listOf("a", " ")
        val classes = 3
        val probs = rows(
            classes,
            row(classes, 0 to 0.05f, 1 to 0.9f, 2 to 0.05f),
            row(classes, 0 to 0.9f, 1 to 0.05f, 2 to 0.05f),
            row(classes, 0 to 0.05f, 1 to 0.9f, 2 to 0.05f),
        )
        val result = OcrCtcDecode.decode(probs, 3, classes, chars)
        assertEquals("aa", result?.text)
    }

    @Test
    fun confidenceIsMeanOfKeptCharacterProbabilities() {
        val chars = listOf("a", "b", " ")
        val classes = 4
        val probs = rows(
            classes,
            row(classes, 0 to 0.05f, 1 to 0.8f, 2 to 0.1f, 3 to 0.05f),
            row(classes, 0 to 0.05f, 1 to 0.1f, 2 to 0.61f, 3 to 0.24f),
        )
        val result = OcrCtcDecode.decode(probs, 2, classes, chars)
        assertNotNull(result)
        assertEquals("ab", result!!.text)
        assertEquals((0.8f + 0.61f) / 2f, result.confidence, 1e-4f)
    }

    @Test
    fun filtersLowConfidenceOutputs() {
        val chars = listOf("a", "b", " ")
        val classes = 4
        val low = rows(
            classes,
            row(classes, 0 to 0.2f, 1 to 0.5f, 2 to 0.2f, 3 to 0.1f),
            row(classes, 0 to 0.2f, 1 to 0.1f, 2 to 0.5f, 3 to 0.2f),
        )
        assertNull(OcrCtcDecode.decode(low, 2, classes, chars))

        val belowBoundary = rows(
            classes,
            row(classes, 0 to 0.2f, 1 to 0.59f, 2 to 0.2f, 3 to 0.01f),
        )
        assertNull(OcrCtcDecode.decode(belowBoundary, 1, classes, chars))

        val atBoundary = rows(
            classes,
            row(classes, 0 to 0.2f, 1 to 0.6f, 2 to 0.19f, 3 to 0.01f),
        )
        assertEquals("a", OcrCtcDecode.decode(atBoundary, 1, classes, chars)?.text)
    }

    @Test
    fun emptyOrAllBlankReturnsNull() {
        val chars = listOf("a", " ")
        val classes = 3
        assertNull(OcrCtcDecode.decode(FloatArray(0), 0, classes, chars))

        val allBlank = rows(
            classes,
            row(classes, 0 to 0.95f, 1 to 0.03f, 2 to 0.02f),
            row(classes, 0 to 0.95f, 1 to 0.03f, 2 to 0.02f),
        )
        assertNull(OcrCtcDecode.decode(allBlank, 2, classes, chars))
    }

    @Test
    fun dictAssetHasExpectedLineCountAndSha256() {
        val candidates = listOf(
            File("src/main/assets/ocr/ppocrv6_small_dict.txt"),
            File("app/src/main/assets/ocr/ppocrv6_small_dict.txt"),
        )
        val file = candidates.firstOrNull { it.isFile }
        assertNotNull("dict asset not found in ${candidates.map { it.absolutePath }}", file)
        val lines = file!!.bufferedReader(Charsets.UTF_8).use { it.readLines() }
        assertEquals(18_708, lines.size)
        assertTrueNoBlankLines(lines)
        val sha = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals("b5f2bfe2bdd9448429e3e82b51c789775d9b42f2403d082b00662eb77e401c5d", sha)
    }

    private fun assertTrueNoBlankLines(lines: List<String>) {
        // Every dictionary entry must be kept verbatim (including single full-width space lines).
        val emptyCount = lines.count { it.isEmpty() }
        assertEquals(0, emptyCount)
    }
}
