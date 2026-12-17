package com.logoremover.app

import android.content.Context
import java.io.File

/** Finds the logo images: the ones built into the app (assets/logos) plus the optional extra one picked in the app. */
object Logos {
    private val EXT = listOf(".png", ".jpg", ".jpeg", ".webp")

    fun isImage(name: String) = EXT.any { name.endsWith(it, true) }

    fun builtinNames(ctx: Context): List<String> =
        (ctx.assets.list("logos") ?: emptyArray()).filter { isImage(it) }.sorted()

    /** Copies the built-in images to a folder (OpenCV needs real files) and adds the extra picked logo. */
    fun allLogoFiles(ctx: Context): List<File> {
        val dir = File(ctx.filesDir, "builtin_logos")
        dir.deleteRecursively()
        dir.mkdirs()
        val out = ArrayList<File>()
        for (n in builtinNames(ctx)) {
            val f = File(dir, n)
            ctx.assets.open("logos/$n").use { i -> f.outputStream().use { i.copyTo(it) } }
            out.add(f)
        }
        val extra = File(ctx.filesDir, "logo.png")
        if (extra.exists()) out.add(extra)
        return out
    }
}
