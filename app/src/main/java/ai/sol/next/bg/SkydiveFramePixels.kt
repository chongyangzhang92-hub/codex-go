// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import android.graphics.Bitmap

/**
 * For one privately owned snapshot only. Read adjacent samples in short runs without
 * touching another row, resampling, or carrying pixels over into a later claim.
 */
internal class SkydiveFramePixels(
    private val width: Int, private val height: Int,
    private val point: (Int, Int) -> Int,
    private val readRow: ((IntArray, Int, Int, Int) -> Unit)?,
) {
    constructor(frame: Bitmap) : this(
        frame.width, frame.height, frame::getPixel,
        if (frame.config == Bitmap.Config.ARGB_8888 && frame.colorSpace?.isSrgb == true) {
            { buffer, x, y, count -> frame.getPixels(buffer, 0, count, x, y, count, 1) }
        } else null,
    )

    private var row: IntArray? = null
    private var rowY = -1
    private var left = 0

    // Keep the existing single-pixel conversion for other color spaces and for
    // translucent pixels where unpremultiplication can introduce rounding.
    private fun exact(c: Int, x: Int, y: Int) = if (c ushr 24 == 255) c else point(x, y)

    fun argb(x: Int, y: Int): Int {
        val load = readRow ?: return point(x, y)
        require(x in 0 until width && y in 0 until height)
        val buffer = row ?: IntArray(128).also { row = it }
        if (y != rowY || x - left !in buffer.indices) {
            rowY = -1
            left = x - x % buffer.size
            load(buffer, left, y, minOf(buffer.size, width - left))
            rowY = y
        }
        return exact(buffer[x - left], x, y)
    }

    private fun luma(c: Int) = ((c ushr 16 and 255) * 3 + (c ushr 8 and 255) * 6 + (c and 255)) / 10

    fun gray(x: Int, y: Int): Int = luma(argb(x, y))

    /** The grid detector has already read this complete snapshot into [pixels]. */
    fun gridLuma(pixels: IntArray): (Int, Int) -> Int {
        if (readRow == null) return ::gray
        require(width.toLong() * height == pixels.size.toLong())
        return { x, y ->
            require(x in 0 until width && y in 0 until height)
            luma(exact(pixels[y * width + x], x, y))
        }
    }
}
