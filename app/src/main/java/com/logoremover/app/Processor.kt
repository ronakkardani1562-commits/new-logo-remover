package com.logoremover.app

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Walks main folder -> subfolders -> .mp4 files, one by one:
 *  1. read the video directly from the folder (no big copy) - falls back to a cache copy if needed
 *  2. sample frames, find the logo in them (parallel)
 *  3. re-encode with the logo area blended away (ffmpeg delogo) only while the logo is visible
 *  4. write "<name>_clean.mp4" into the SAME folder the video came from
 *  5. delete the original (only after the new file is verified)
 */
class Processor(
    private val ctx: Context,
    private val useHardware: Boolean,
    private val textHint: String?,
    private val leadMs: Int,
    private val tailMs: Int,
    private val log: (String) -> Unit,
    private val progress: (done: Int, total: Int, name: String) -> Unit
) {

    companion object {
        const val SAMPLE_FPS = 3.0
        const val DETECT_WIDTH = 640
        const val DETECT_WIDTH_TEXT = 960   // wider frames when text recognition is used
        const val PAD_PIXELS = 6
        const val MERGE_GAP_SECONDS = 0.8
        const val MERGE_POS_TOLERANCE = 14
        const val SUFFIX = "_clean"
    }

    @Volatile private var cancelled = false

    // The logo is only sampled SAMPLE_FPS times per second, so its exact first frame lies somewhere
    // in the gap before the first detection. Lead-in below that gap would risk showing the logo.
    private var leadSeconds = 0.5
    private var tailSeconds = 0.3

    fun cancel() {
        cancelled = true
        FFmpegKit.cancel()
    }

    private data class Seg(var start: Double, var end: Double, val x: Int, val y: Int, val w: Int, val h: Int)

    fun run(treeUri: Uri, logoFiles: List<File>, threshold: Double) {
        val root = DocumentFile.fromTreeUri(ctx, treeUri)
        if (root == null || !root.canWrite()) { log("Cannot open/write the selected folder"); return }

        val minLead = 1.0 / SAMPLE_FPS + 0.02
        leadSeconds = max(leadMs / 1000.0, minLead)
        tailSeconds = max(tailMs / 1000.0, 0.0)
        if (leadMs / 1000.0 < minLead) {
            log("Lead-in raised to ${(minLead * 1000).toInt()} ms (the video is checked ${SAMPLE_FPS.toInt()} times per second)")
        }

        val detector = LogoDetector(logoFiles, threshold, textHint)
        try {
            log("Using ${detector.logoCount} logo image(s)" + if (detector.usesText) " + typed text" else "")
            if (!detector.hasTemplate && !detector.usesText) {
                log("No usable logo image or text - nothing to do")
                return
            }
            runAll(root, detector)
        } finally {
            detector.close()
        }
    }

    private fun runAll(root: DocumentFile, detector: LogoDetector) {
        val videos = ArrayList<Pair<DocumentFile, DocumentFile>>()   // (video, its parent folder)
        collect(root, videos)
        log("Found ${videos.size} video(s) to check")

        var done = 0
        for ((file, parent) in videos) {
            if (cancelled) break
            done++
            progress(done, videos.size, file.name ?: "")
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

    private fun extractFrames(inputArg: String, dw: Int, dir: File): Boolean {
        val s = FFmpegKit.executeWithArguments(
            arrayOf(
                "-y", "-i", inputArg,
                "-an", "-sn",
                "-vf", "fps=$SAMPLE_FPS,scale=$dw:-2",
                "-q:v", "3",
                File(dir, "f_%06d.jpg").path
            )
        )
        return ReturnCode.isSuccess(s.returnCode)
    }

    private fun encode(inputArg: String, script: File, output: File, videoArgs: List<String>): Boolean {
        output.delete()
        val args = ArrayList<String>()
        args += listOf("-y", "-i", inputArg, "-filter_script:v", script.path)
        args += videoArgs
        args += listOf("-c:a", "copy", "-movflags", "+faststart", output.path)
        val s = FFmpegKit.executeWithArguments(args.toTypedArray())
        return ReturnCode.isSuccess(s.returnCode) && output.exists() && output.length() > 0
    }

    private fun processOne(file: DocumentFile, parent: DocumentFile, detector: LogoDetector) {
        val name = file.name ?: return
        val outName = name.substringBeforeLast('.') + SUFFIX + ".mp4"
        if (parent.findFile(outName) != null) { log("  already processed, skipping"); return }

        val work = File(ctx.cacheDir, "work")
        work.deleteRecursively(); work.mkdirs()
        val localCopy = File(work, "in.mp4")
        val output = File(work, "out.mp4")
        val framesDir = File(work, "frames").apply { mkdirs() }
        var useCopy = false

        // Each ffmpeg call needs its own fresh "saf:" parameter when reading straight from the folder.
        fun inputArg(): String =
            if (useCopy) localCopy.path else FFmpegKitConfig.getSafParameterForRead(ctx, file.uri)

        fun makeCopy() {
            log("  copying to work area...")
            ctx.contentResolver.openInputStream(file.uri)!!.use { i -> localCopy.outputStream().use { i.copyTo(it) } }
            useCopy = true
        }

        try {
            // video size (after rotation = same as ffmpeg's auto-rotated frames) and bitrate
            val mmr = MediaMetadataRetriever()
            mmr.setDataSource(ctx, file.uri)
            var w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)!!.toInt()
            var h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)!!.toInt()
            val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0
            val srcBitrate = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
            mmr.release()
            if (rot == 90 || rot == 270) { val t = w; w = h; h = t }

            // sample frames
            log("  searching for the logo...")
            val dw = min(if (detector.usesText) DETECT_WIDTH_TEXT else DETECT_WIDTH, w) / 2 * 2
            val scale = dw.toDouble() / w
            var ok = extractFrames(inputArg(), dw, framesDir)
            if (!ok && !cancelled) {
                makeCopy()
                framesDir.deleteRecursively(); framesDir.mkdirs()
                ok = extractFrames(inputArg(), dw, framesDir)
            }
            if (cancelled) return
            if (!ok) { log("  could not read video frames"); return }

            val frames = framesDir.listFiles()!!.sortedBy { it.name }
            val hits = detector.detect(frames, SAMPLE_FPS, scale) { cancelled }
            framesDir.deleteRecursively()
            if (cancelled) return

            if (detector.hasTemplate) {
                log("  best image match ${(detector.bestScoreSeen * 100).toInt()}% (needs ${(detector.threshold * 100).toInt()}%)")
            }
            if (detector.usesText) log("  logo text read in ${detector.textHits.get()} frame(s)")
            if (hits.isEmpty()) {
                log("  no logo found - original left untouched. Try lowering 'Detection strictness' to just under the best match.")
                return
            }

            // group hits into time segments
            val segs = ArrayList<Seg>()
            for (hit in hits.sortedBy { it.t }) {
                val last = segs.lastOrNull()
                if (last != null && hit.t - last.end <= MERGE_GAP_SECONDS &&
                    abs(hit.x - last.x) <= MERGE_POS_TOLERANCE && abs(hit.y - last.y) <= MERGE_POS_TOLERANCE
                ) last.end = hit.t
                else segs.add(Seg(hit.t, hit.t, hit.x, hit.y, hit.w, hit.h))
            }
            log("  logo seen in ${segs.size} place(s)/moment(s)")

            // one delogo per segment, enabled only during that time
            val filter = segs.joinToString(",") { s ->
                val x = max(1, s.x - PAD_PIXELS)
                val y = max(1, s.y - PAD_PIXELS)
                val bw = min(s.w + 2 * PAD_PIXELS, w - 1 - x)
                val bh = min(s.h + 2 * PAD_PIXELS, h - 1 - y)
                val a = max(0.0, s.start - leadSeconds)
                val b = s.end + tailSeconds
                String.format(Locale.US, "delogo=x=%d:y=%d:w=%d:h=%d:enable='between(t,%.2f,%.2f)'", x, y, bw, bh, a, b)
            }
            val script = File(work, "filter.txt").apply { writeText(filter) }

            // encoder choice: hardware = much faster (bitrate kept at least as high as the source);
            // software x264 = best quality per size. The other one is the automatic fallback.
            val bitrate = min(max(srcBitrate, 4_000_000L), 40_000_000L)
            val hw = listOf("-c:v", "h264_mediacodec", "-b:v", bitrate.toString())
            val sw = listOf("-c:v", "libx264", "-preset", "veryfast", "-crf", "18")
            val order = if (useHardware) listOf(hw, sw) else listOf(sw, hw)

            fun tryEncoders(): Boolean {
                for ((idx, codec) in order.withIndex()) {
                    if (encode(inputArg(), script, output, codec)) return true
                    if (cancelled) return false
                    if (idx == 0) log("  first encoder failed, trying the other one...")
                }
                return false
            }

            log("  removing logo and encoding (${if (useHardware) "hardware" else "software"} encoder)...")
            var encoded = tryEncoders()
            if (!encoded && !useCopy && !cancelled) {
                makeCopy()
                encoded = tryEncoders()
            }
            if (cancelled) return
            if (!encoded) { log("  encoding failed - original kept"); return }

            // save next to the original, verify, then delete original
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
}
