// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * Only a re-encoded frame lives in memory. No original URI, name, location or profile goes on the
 * wire.
 */
internal class ImageKnowledge
private constructor(val id: String, private val jpeg: ByteArray, val preview: String) {
    private var request: Generation? = null
    private var closed = false
    private var analyzed = false

    @Synchronized
    fun close() {
        closed = true
        request?.cancel()
        jpeg.fill(0)
    }

    fun recognize(confirmed: Boolean, send: (ByteArray, Generation) -> String): JSONObject {
        require(confirmed) { "invalid" }
        return process { bytes, token ->
            val text = send(bytes, token)
            require(text.isNotBlank()) { "noText" }
            require(text.length <= 25000) { "imageIncomplete" }
            obj("title" to text.lineSequence().first().take(40), "text" to text)
        }
    }

    /** No lock held across a network call. A cancelled response cannot be committed. */
    fun analyze(
        confirmed: Boolean,
        lang: String,
        send: (JSONObject, Generation) -> JSONObject,
    ): JSONObject {
        require(confirmed) { "invalid" }
        return process { bytes, token ->
            val content =
                JSONArray()
                    .put(obj("type" to "text", "text" to "Extract the note as JSON."))
                    .put(obj("type" to "image_url", "image_url" to obj("url" to dataUrl(bytes))))
            ImageDistillation.parse(send(ImageDistillation.request(content, lang), token))
        }
    }

    private fun process(run: (ByteArray, Generation) -> JSONObject): JSONObject {
        val token = Generation()
        val bytes =
            synchronized(this) {
                check(!closed && !analyzed && request == null) { "STALE" }
                request = token
                jpeg.copyOf()
            }
        try {
            val note = run(bytes, token)
            synchronized(this) {
                check(!closed && !token.cancelled) { "STALE" }
                analyzed = true
                jpeg.fill(0)
            }
            return note
        } finally {
            bytes.fill(0)
            synchronized(this) { request = null }
        }
    }

    @Synchronized
    fun save(db: Library, title: String, text: String, project: String): String {
        check(analyzed && !closed) { "STALE" }
        require(
            title.trim().length in 1..180 &&
                text.trim().length in 1..25000 &&
                project.trim().length <= 120
        ) {
            "LIMIT"
        }
        val result = db.addDocument(id, title.trim(), "image", listOf(text.trim()), project.trim())
        close()
        return result
    }

    companion object {
        private fun dataUrl(bytes: ByteArray) =
            "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)

        private fun Bitmap.encode(quality: Int) =
            ByteArrayOutputStream().use {
                check(compress(Bitmap.CompressFormat.JPEG, quality, it)) { "imageType" }
                it.toByteArray()
            }

        fun read(input: InputStream): ImageKnowledge {
            val source = ByteArrayOutputStream()
            val part = ByteArray(16384)
            while (true) {
                val count = input.read(part)
                if (count < 0) break
                require(source.size() + count <= 16 * 1024 * 1024) { "fileLarge" }
                source.write(part, 0, count)
            }
            val bytes = source.toByteArray()
            try {
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                val w = options.outWidth
                val h = options.outHeight
                require(
                    options.outMimeType in setOf("image/jpeg", "image/png", "image/webp") &&
                        w > 0 &&
                        h > 0
                ) {
                    "imageType"
                }
                require(maxOf(w, h) <= 24576 && w.toLong() * h <= 120_000_000L) { "fileLarge" }
                val orientation =
                    runCatching {
                            ExifInterface(bytes.inputStream())
                                .getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)
                        }
                        .getOrDefault(1)
                options.inJustDecodeBounds = false
                options.inSampleSize = 1
                while (
                    maxOf(w, h) / options.inSampleSize > 3200 ||
                        w.toLong() * h / (options.inSampleSize * options.inSampleSize) > 6_000_000
                ) options.inSampleSize *= 2
                val raw =
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                        ?: error("imageType")
                val rotation =
                    Matrix().apply {
                        when (orientation) {
                            2 -> setScale(-1f, 1f)
                            3 -> setRotate(180f)
                            4 -> setScale(1f, -1f)
                            5 -> {
                                setRotate(90f)
                                postScale(-1f, 1f)
                            }
                            6 -> setRotate(90f)
                            7 -> {
                                setRotate(-90f)
                                postScale(-1f, 1f)
                            }
                            8 -> setRotate(-90f)
                        }
                    }
                val upright = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, rotation, true)
                if (raw !== upright) raw.recycle()
                val image =
                    if (upright.hasAlpha()) {
                        val flat =
                            Bitmap.createBitmap(
                                upright.width,
                                upright.height,
                                Bitmap.Config.ARGB_8888,
                            )
                        Canvas(flat).apply {
                            drawColor(Color.WHITE)
                            drawBitmap(upright, 0f, 0f, null)
                        }
                        upright.recycle()
                        flat
                    } else upright
                try {
                    val jpeg = image.encode(93)
                    require(jpeg.size <= 8 * 1024 * 1024) { "fileLarge" }
                    val scale = maxOf(image.width, image.height).coerceAtLeast(960) / 960.0
                    val thumb =
                        Bitmap.createScaledBitmap(
                            image,
                            (image.width / scale).toInt().coerceAtLeast(1),
                            (image.height / scale).toInt().coerceAtLeast(1),
                            true,
                        )
                    val preview = dataUrl(thumb.encode(82))
                    if (thumb !== image) thumb.recycle()
                    return ImageKnowledge(UUID.randomUUID().toString(), jpeg, preview)
                } finally {
                    image.recycle()
                }
            } finally {
                bytes.fill(0)
                part.fill(0)
            }
        }
    }
}
