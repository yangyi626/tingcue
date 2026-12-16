// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import kotlin.math.roundToInt

internal class ScanReader(private val context: Context, private val bytes: ByteArray) : Closeable {
    private var renderer: PdfRenderer? = null

    // PdfRenderer needs a seekable descriptor. Unlink before writing anything private.
    private fun open(): PdfRenderer {
        val file = File.createTempFile("scan", ".pdf", context.cacheDir)
        try {
            file.outputStream().use { out ->
                val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                try {
                    check(file.delete())
                    out.write(bytes)
                    return PdfRenderer(fd)
                } catch (e: Exception) {
                    fd.close()
                    throw e
                }
            }
        } finally {
            file.delete()
        }
    }

    fun page(index: Int): ByteArray {
        val pdf = renderer ?: open().also { renderer = it }
        return pdf.openPage(index).use { page ->
            require(page.width > 0 && page.height > 0) { "fileType" }
            val scale = 2240.0 / maxOf(page.width, page.height)
            val bitmap =
                Bitmap.createBitmap(
                    (page.width * scale).roundToInt().coerceAtLeast(1),
                    (page.height * scale).roundToInt().coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888,
                )
            try {
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                ByteArrayOutputStream().use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, 94, out)) { "ocrFailed" }
                    out.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
        }
    }

    override fun close() {
        renderer?.close()
    }
}
