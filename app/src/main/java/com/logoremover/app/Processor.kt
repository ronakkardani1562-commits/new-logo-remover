package com.logoremover.app

import android.content.Context
import android.media.MediaMetadataRetriever
import androidx.documentfile.provider.DocumentFile
import android.net.Uri
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Walks main folder -> subfolders -> .mp4 files, one by one:
 *  1. copy video to cache
 *  2. sample frames, find the logo in them
 *  3. re-encode with the logo area blended away (ffmpeg delogo) only while the logo is visible
 *  4. write "<name>_clean.mp4" into the SAME folder the video came from
 *  5. delete the original (only after the new file is verified)
 */
class Processor(private val ctx: Context, private val log: (String) -> Unit) {

    companion object {
        const val SAMPLE_FPS = 3.0       // frames per second used for logo search
        const val DETECT_WIDTH = 640     // frames are scaled to this width for searching
        const val PAD_PIXELS = 6         // extra margin around the logo box
        const val PAD_SECONDS = 0.40     // extra time before/after each detection
        const val MERGE_GAP_SECONDS = 0.8
        const val MERGE_POS_TOLERANCE = 14
        const val SUFFIX = "_clean"
    }

    @Volatile private var cancelled = false

    fun cancel() {
        cancelled = true
        FFmpegKit.cancel()
    }

    private data class Seg(var start: Double, var end: Double, val x: Int, val y: Int, val w: Int, val h: Int)

    fun run(treeUri: Uri, logoFile: File, threshold: Double) {
        val root = DocumentFile.fromTreeUri(ctx, treeUri)
        if (root == null || !root.canWrite()) { log("Cannot open/write the selected folder"); return }

        val detector = LogoDetector(logoFile, threshold)
        val videos = ArrayList<Pair<DocumentFile, DocumentFile>>()   // (video, its parent folder)
        collect(root, videos)
        log("Found ${videos.size} video(s) to check")

        var done = 0
        for ((file, parent) in videos) {
            if (cancelled) break
            done++
            log("")
            log("[$done/${videos.size}] ${parent.name}/${file.name}")
            try {
                processOne(file, parent, detector)
            } catch (e: Exception) {
                log("  failed: ${e.message}")
            }
        }
        log(if (cancelled) "Stopped." else "All done.")
    }

    private fun collect(dir: DocumentFile, out: MutableList<Pair<DocumentFile, DocumentFile>>) {
        for (f in dir.listFiles()) {
            val name = f.name ?: continue
            if (f.isDirectory) collect(f, out)
            else if (name.endsWith(".mp4", true) && !name.substringBeforeLast('.').endsWith(SUFFIX)) {
                out.add(f to dir)
            }
        }
    }

    private fun processOne(file: DocumentFile, parent: DocumentFile, detector: LogoDetector) {
        val name = file.name ?: return
        val outName = name.substringBeforeLast('.') + SUFFIX + ".mp4"
        if (parent.findFile(outName) != null) { log("  already processed, skipping"); return }

        val work = File(ctx.cacheDir, "work")
        work.deleteRecursively(); work.mkdirs()
        val input = File(work, "in.mp4")
        val output = File(work, "out.mp4")
        val framesDir = File(work, "frames").apply { mkdirs() }

        try {
            // 1. copy to cache
            log("  copying to work area...")
            ctx.contentResolver.openInputStream(file.uri)!!.use { i -> input.outputStream().use { i.copyTo(it) } }

            // 2. video size (after rotation, same as ffmpeg's auto-rotated frames)
            val mmr = MediaMetadataRetriever()
            mmr.setDataSource(input.path)
            var w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)!!.toInt()
            var h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)!!.toInt()
            val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0
            mmr.release()
            if (rot == 90 || rot == 270) { val t = w; w = h; h = t }

            // 3. sample frames
            log("  searching for the logo...")
            val dw = min(DETECT_WIDTH, w) / 2 * 2
            val scale = dw.toDouble() / w
            val ex = FFmpegKit.executeWithArguments(
                arrayOf(
                    "-y", "-i", input.path,
                    "-vf", "fps=$SAMPLE_FPS,scale=$dw:-2",
                    "-q:v", "3",
                    File(framesDir, "f_%06d.jpg").path
                )
            )
            if (cancelled) return
            if (!ReturnCode.isSuccess(ex.returnCode)) { log("  could not read video frames"); return }

            val frames = framesDir.listFiles()!!.sortedBy { it.name }
            val hits = detector.detect(frames, SAMPLE_FPS, scale) { cancelled }
            framesDir.deleteRecursively()
            if (cancelled) return

            log("  best match ${(detector.bestScoreSeen * 100).toInt()}% (needs ${(detector.threshold * 100).toInt()}%)")
            if (hits.isEmpty()) {
                log("  no logo found - original left untouched. Try lowering 'Detection strictness' to just under the best match.")
                return
            }

            // 4. group hits into time segments
            val segs = ArrayList<Seg>()
            for (hit in hits.sortedBy { it.t }) {
                val last = segs.lastOrNull()
                if (last != null && hit.t - last.end <= MERGE_GAP_SECONDS &&
                    abs(hit.x - last.x) <= MERGE_POS_TOLERANCE && abs(hit.y - last.y) <= MERGE_POS_TOLERANCE
                ) last.end = hit.t
                else segs.add(Seg(hit.t, hit.t, hit.x, hit.y, hit.w, hit.h))
            }
            log("  logo seen in ${segs.size} place(s)/moment(s)")

            // 5. filter script: one delogo per segment, enabled only during that time
            val filter = segs.joinToString(",") { s ->
                val x = max(1, s.x - PAD_PIXELS)
                val y = max(1, s.y - PAD_PIXELS)
                val bw = min(s.w + 2 * PAD_PIXELS, w - 1 - x)
                val bh = min(s.h + 2 * PAD_PIXELS, h - 1 - y)
                val a = max(0.0, s.start - PAD_SECONDS)
                val b = s.end + PAD_SECONDS
                String.format(Locale.US, "delogo=x=%d:y=%d:w=%d:h=%d:enable='between(t,%.2f,%.2f)'", x, y, bw, bh, a, b)
            }
            val script = File(work, "filter.txt").apply { writeText(filter) }

            // 6. encode (try libx264, fall back to the phone's hardware encoder)
            log("  removing logo and encoding (this can take a while)...")
            var ok = encode(input, script, output, listOf("-c:v", "libx264", "-preset", "veryfast", "-crf", "18"))
            if (!ok && !cancelled) {
                log("  libx264 not available, using hardware encoder")
                ok = encode(input, script, output, listOf("-c:v", "h264_mediacodec", "-b:v", "8M"))
            }
            if (!ok || !output.exists() || output.length() == 0L) { log("  encoding failed - original kept"); return }

            // 7. save next to the original, verify, then delete original
            val target = parent.createFile("video/mp4", outName)
            if (target == null) { log("  cannot create output file - original kept"); return }
            ctx.contentResolver.openOutputStream(target.uri)!!.use { o -> output.inputStream().use { it.copyTo(o) } }
            if (target.length() != output.length()) {
                target.delete()
                log("  copy check failed - original kept")
                return
            }
            if (file.delete()) log("  done -> $outName (original deleted)")
            else log("  done -> $outName (could not delete original)")
        } finally {
            work.deleteRecursively()
        }
    }

    private fun encode(input: File, script: File, output: File, videoArgs: List<String>): Boolean {
        output.delete()
        val args = ArrayList<String>()
        args += listOf("-y", "-i", input.path, "-filter_script:v", script.path)
        args += videoArgs
        args += listOf("-c:a", "copy", "-movflags", "+faststart", output.path)
        val s = FFmpegKit.executeWithArguments(args.toTypedArray())
        return ReturnCode.isSuccess(s.returnCode)
    }
}
