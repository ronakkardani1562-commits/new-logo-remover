package com.logoremover.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray

/** One place where a logo was found, in ORIGINAL video pixel coordinates. */
data class Hit(val t: Double, val x: Int, val y: Int, val w: Int, val h: Int)

/**
 * Finds logos in video frames, two ways (either or both can be used):
 *  1. IMAGE: any number of logo images, each matched with OpenCV template matching on EDGE maps -
 *     background colour does not matter and several sizes are tried.
 *  2. TEXT: if no image matches on a frame, the left/right strips are read with text recognition
 *     and searched for the typed logo text.
 * Only the left and right strips of each frame are searched.
 */
class LogoDetector(logoFiles: List<File>, val threshold: Double, textHint: String?) : AutoCloseable {

    companion object {
        const val SIDE_FRACTION = 0.35
        val SIZE_FACTORS = doubleArrayOf(0.6, 0.75, 0.9, 1.0, 1.15, 1.35, 1.6)
    }

    private class Logo(val gray: Mat, val mask: Mat?)
    private class Tpl(val edges: Mat, val mask: Mat?, val origW: Int, val origH: Int)

    private val logos = ArrayList<Logo>()

    private val finder: TextFinder? =
        if (!textHint.isNullOrBlank()) TextFinder(textHint).takeIf { it.usable } else null

    val logoCount: Int get() = logos.size
    val hasTemplate: Boolean get() = logos.isNotEmpty()
    val usesText: Boolean get() = finder != null

    /** Highest image-match score seen in the last detect() call (0..1). */
    var bestScoreSeen = 0.0
        private set

    /** Frames where the typed text was found in the last detect() call. */
    val textHits = AtomicInteger(0)

    init {
        for (f in logoFiles) {
            val raw = Imgcodecs.imread(f.path, Imgcodecs.IMREAD_UNCHANGED)
            if (raw.empty()) { raw.release(); continue }     // skip unreadable images
            val gray = Mat()
            var mask: Mat? = null
            when (raw.channels()) {
                4 -> {
                    Imgproc.cvtColor(raw, gray, Imgproc.COLOR_BGRA2GRAY)
                    val ch = ArrayList<Mat>()
                    Core.split(raw, ch)
                    val m = Mat()
                    Imgproc.threshold(ch[3], m, 20.0, 255.0, Imgproc.THRESH_BINARY)
                    if (Core.countNonZero(m) < m.total()) mask = m else m.release()
                    ch.forEach { it.release() }
                }
                3 -> Imgproc.cvtColor(raw, gray, Imgproc.COLOR_BGR2GRAY)
                else -> raw.copyTo(gray)
            }
            raw.release()
            logos.add(Logo(gray, mask))
        }
    }

    override fun close() {
        finder?.close()
        logos.forEach { it.gray.release(); it.mask?.release() }
    }

    /** Gradient-magnitude image (float) - bright where there are edges. */
    private fun edgeMap(src: Mat): Mat {
        val f = Mat()
        src.convertTo(f, CvType.CV_32F)
        val gx = Mat()
        val gy = Mat()
        Imgproc.Sobel(f, gx, CvType.CV_32F, 1, 0)
        Imgproc.Sobel(f, gy, CvType.CV_32F, 0, 1)
        val mag = Mat()
        Core.magnitude(gx, gy, mag)
        f.release(); gx.release(); gy.release()
        return mag
    }

    /** One list of templates (different sizes) per logo image. */
    private fun buildTemplates(detScale: Double): List<List<Tpl>> {
        val groups = ArrayList<List<Tpl>>()
        for (logo in logos) {
            val list = ArrayList<Tpl>()
            for (s in SIZE_FACTORS) {
                val k = detScale * s
                val tw = Math.round(logo.gray.cols() * k).toInt()
                val th = Math.round(logo.gray.rows() * k).toInt()
                if (tw < 8 || th < 6) continue
                val g = Mat()
                Imgproc.resize(logo.gray, g, Size(tw.toDouble(), th.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
                val e = edgeMap(g)
                g.release()
                var m: Mat? = null
                if (logo.mask != null) {
                    val mm = Mat()
                    Imgproc.resize(logo.mask, mm, Size(tw.toDouble(), th.toDouble()), 0.0, 0.0, Imgproc.INTER_NEAREST)
                    Imgproc.threshold(mm, mm, 127.0, 255.0, Imgproc.THRESH_BINARY)
                    val mf = Mat()
                    mm.convertTo(mf, CvType.CV_32F, 1.0 / 255.0)
                    mm.release()
                    m = mf
                }
                list.add(Tpl(e, m, Math.round(logo.gray.cols() * s).toInt(), Math.round(logo.gray.rows() * s).toInt()))
            }
            groups.add(list)
        }
        return groups
    }

    private class FrameResult(
        val i: Int, val score: Double, val x: Int, val y: Int, val w: Int, val h: Int, val fromText: Boolean
    )

    /**
     * Frames are scanned in parallel on up to 4 threads.
     * Speed-up that keeps accuracy: once a size is confidently found for a logo, the following frames
     * only try that size and its two neighbours for THAT logo - and every 10th frame still tries ALL
     * sizes of ALL logos as a safety check.
     *
     * @param frames  extracted jpg frames, sorted by name
     * @param fps     sampling rate used when extracting frames
     * @param scale   detectionWidth / originalWidth
     */
    fun detect(frames: List<File>, fps: Double, scale: Double, isCancelled: () -> Boolean): List<Hit> {
        bestScoreSeen = 0.0
        textHits.set(0)
        val groups = buildTemplates(scale)
        if (groups.all { it.isEmpty() } && finder == null) return emptyList()

        val locked = AtomicIntegerArray(groups.size)
        for (g in groups.indices) locked.set(g, -1)

        val threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()))
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures = frames.mapIndexed { i, f ->
                pool.submit(Callable<FrameResult?> { scanFrame(i, f, groups, scale, locked, isCancelled) })
            }
            val hits = ArrayList<Hit>()
            for (fu in futures) {
                val r = fu.get() ?: continue
                if (!r.fromText && r.score > bestScoreSeen) bestScoreSeen = r.score
                if (r.fromText || r.score >= threshold) {
                    hits.add(
                        Hit(
                            t = r.i / fps,
                            x = Math.round(r.x / scale).toInt(),
                            y = Math.round(r.y / scale).toInt(),
                            w = r.w,
                            h = r.h
                        )
                    )
                }
            }
            return hits
        } finally {
            pool.shutdownNow()
            groups.forEach { g -> g.forEach { it.edges.release(); it.mask?.release() } }
        }
    }

    private fun scanFrame(
        i: Int, f: File, groups: List<List<Tpl>>, scale: Double,
        locked: AtomicIntegerArray, isCancelled: () -> Boolean
    ): FrameResult? {
        if (isCancelled()) return null
        val img = Imgcodecs.imread(f.path, Imgcodecs.IMREAD_GRAYSCALE)
        if (img.empty()) return null

        val sideW = (img.cols() * SIDE_FRACTION).toInt()
        val regions = listOf(
            Rect(0, 0, sideW, img.rows()),
            Rect(img.cols() - sideW, 0, sideW, img.rows())
        )

        var bestScore = -1.0
        var bestG = -1
        var bestIdx = -1
        var bestX = 0
        var bestY = 0

        if (groups.any { it.isNotEmpty() }) {
            val em = edgeMap(img)
            val lockNow = IntArray(groups.size) { locked.get(it) }
            for (r in regions) {
                val roi = em.submat(r)
                for ((g, tpls) in groups.withIndex()) {
                    if (tpls.isEmpty()) continue
                    val lock = lockNow[g]
                    val indices: IntRange =
                        if (lock < 0 || i % 10 == 0) tpls.indices
                        else Math.max(0, lock - 1)..Math.min(tpls.size - 1, lock + 1)
                    for (ti in indices) {
                        val t = tpls[ti]
                        if (r.width < t.edges.cols() || r.height < t.edges.rows()) continue
                        val result = Mat()
                        try {
                            if (t.mask != null) {
                                Imgproc.matchTemplate(roi, t.edges, result, Imgproc.TM_CCOEFF_NORMED, t.mask)
                            } else {
                                Imgproc.matchTemplate(roi, t.edges, result, Imgproc.TM_CCOEFF_NORMED)
                            }
                            val mm = Core.minMaxLoc(result)
                            if (mm.maxVal.isFinite() && mm.maxVal > bestScore) {
                                bestScore = mm.maxVal
                                bestG = g
                                bestIdx = ti
                                bestX = r.x + mm.maxLoc.x.toInt()
                                bestY = r.y + mm.maxLoc.y.toInt()
                            }
                        } finally {
                            result.release()
                        }
                    }
                }
                roi.release()
            }
            em.release()
        }

        // an image matched well enough -> done
        if (bestIdx >= 0 && bestScore >= threshold) {
            img.release()
            if (bestScore >= threshold + 0.15) locked.set(bestG, bestIdx)
            val t = groups[bestG][bestIdx]
            return FrameResult(i, bestScore, bestX, bestY, t.origW, t.origH, false)
        }

        // otherwise try reading the typed text
        if (finder != null) {
            val bmp = BitmapFactory.decodeFile(f.path)
            if (bmp != null) {
                try {
                    for (r in regions) {
                        val strip = Bitmap.createBitmap(bmp, r.x, 0, r.width, bmp.height)
                        val box = try { finder.find(strip) } finally { strip.recycle() }
                        if (box != null) {
                            textHits.incrementAndGet()
                            img.release()
                            return FrameResult(
                                i, 1.0, r.x + box.x, box.y,
                                Math.round(box.w / scale).toInt(), Math.round(box.h / scale).toInt(), true
                            )
                        }
                    }
                } finally {
                    bmp.recycle()
                }
            }
        }
        img.release()

        return if (bestIdx >= 0) {
            val t = groups[bestG][bestIdx]
            FrameResult(i, bestScore, bestX, bestY, t.origW, t.origH, false)
        } else null
    }
}
