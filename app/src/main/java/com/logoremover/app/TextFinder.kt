package com.logoremover.app

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.math.max
import kotlin.math.min

/**
 * Reads text from an image (on the phone, no internet) and finds the line that matches the typed
 * logo text. Matching ignores upper/lower case and punctuation and allows small reading mistakes.
 */
class TextFinder(hint: String) : AutoCloseable {

    data class Box(val x: Int, val y: Int, val w: Int, val h: Int)

    private val target = normalize(hint)
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    val usable: Boolean get() = target.length >= 3

    fun find(bmp: Bitmap): Box? {
        if (!usable) return null
        val result = try {
            Tasks.await(recognizer.process(InputImage.fromBitmap(bmp, 0)))
        } catch (e: Exception) {
            return null
        }
        for (block in result.textBlocks) {
            for (line in block.lines) {
                val b = line.boundingBox ?: continue
                if (matches(normalize(line.text))) return Box(b.left, b.top, b.width(), b.height())
            }
        }
        return null
    }

    override fun close() {
        recognizer.close()
    }

    private fun normalize(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    private fun matches(line: String): Boolean {
        val m = target.length
        if (line.length < m - 1) return false
        if (line.contains(target)) return true
        val tolerance = max(1, m / 4)
        for (len in (m - 1)..(m + 1)) {
            if (len > line.length) continue
            for (start in 0..(line.length - len)) {
                if (editDistance(line.substring(start, start + len), target) <= tolerance) return true
            }
        }
        return false
    }

    private fun editDistance(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = min(min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            prev = cur
        }
        return prev[b.length]
    }
}
