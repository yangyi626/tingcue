// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The import worker waits for consent once, after local inspection, before rendering any pages. */
internal class FileImport(
    private val send: ((ByteArray, Generation) -> String)? = null,
    private val update: () -> Unit = {},
) {
    private val ticket = UUID.randomUUID().toString()
    private val decision = CountDownLatch(1)
    private val token = Generation()
    private var saving = false
    private var approved = false
    private var requested = emptyList<Int>()
    private var total = 0
    private var mediaSeconds = 0
    var page = 0
        private set

    var notice = "imported"

    @Synchronized
    fun status() =
        when {
            saving || requested.isEmpty() -> null
            !approved && !token.cancelled ->
                obj("ticket" to ticket, "pages" to org.json.JSONArray(requested), "total" to total)
            else -> obj("page" to page, "total" to total, "stopping" to token.cancelled)
        }?.also { if (mediaSeconds > 0) it.put("mediaSeconds", mediaSeconds) }

    fun authorizeMedia(seconds: Int, parts: Int) {
        require(seconds in 1..1800 && parts in 1..90) { "mediaDuration" }
        mediaSeconds = seconds
        authorize((1..parts).toList(), parts)
    }

    fun segment(number: Int, action: (Generation) -> String): String {
        synchronized(this) {
            checkActive()
            check(mediaSeconds > 0 && approved) { "invalid" }
            require(number in requested) { "mediaDuration" }
            page = number
        }
        update()
        checkActive()
        return try {
            action(token).also { checkActive() }
        } catch (e: Exception) {
            checkActive()
            throw e
        }
    }

    @Synchronized
    fun cancel() {
        if (!saving) {
            token.cancel()
            decision.countDown()
        }
    }

    fun checkActive() = check(!token.cancelled) { "importCancelled" }

    fun authorize(numbers: List<Int>, pages: Int) {
        check(send != null || mediaSeconds > 0) { "noKey" }
        synchronized(this) {
            checkActive()
            check(requested.isEmpty() && numbers.isNotEmpty()) { "invalid" }
            requested = numbers.toList()
            total = pages
        }
        update()
        if (!decision.await(3, TimeUnit.MINUTES)) cancel()
        checkActive()
        check(approved) { "importCancelled" }
    }

    @Synchronized
    fun confirm(id: String, confirmed: Boolean) {
        checkActive()
        check(!approved && requested.isNotEmpty() && confirmed && ticket == id) { "STALE" }
        approved = true
        page = requested.first()
        decision.countDown()
    }

    fun recognize(number: Int, render: () -> ByteArray): String {
        synchronized(this) {
            checkActive()
            require(approved && number in requested) { "invalid" }
            page = number
        }
        update()
        checkActive()
        val bytes = render()
        val text =
            try {
                checkActive()
                checkNotNull(send)(bytes, token)
            } finally {
                bytes.fill(0)
            }
        checkActive()
        if (text.isBlank()) notice = "ocrPartial"
        else if (notice == "imported") notice = "ocrImported"
        return text
    }

    @Synchronized
    fun beforeSave() {
        checkActive()
        saving = true
        if (page != 0) {
            page = 0
            update()
        }
    }
}
