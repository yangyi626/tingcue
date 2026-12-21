package io.tingcue.lite

import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper

internal val markdownTypes =
    setOf(
        "text/markdown",
        "text/x-markdown",
        "application/markdown",
        "application/x-markdown",
        "text/md",
    )

// Some providers, including Android file pickers, return a generic MIME for .md.
internal fun Library.importDocument(
    bytes: ByteArray,
    name: String,
    mime: String?,
    progress: FileImport = FileImport(),
): String {
    val id = Library.fileId(bytes)
    if (document(id) != null) {
        progress.notice = "fileExists"
        return id
    }
    val type = mime?.substringBefore(';')?.trim()?.lowercase()
    val format = dataFormat(name, type)
    val markdown =
        name.endsWith(".md", true) || name.endsWith(".markdown", true) || type in markdownTypes
    val pdf = bytes.take(5).toByteArray().toString(Charsets.US_ASCII) == "%PDF-"
    val pages =
        when {
            pdf -> readPdf(bytes, progress)
            name.endsWith(".pdf", true) || type == "application/pdf" -> error("fileType")
            format != null || markdown || name.endsWith(".txt", true) || type == "text/plain" -> {
                val text =
                    try {
                        bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
                    } catch (_: java.nio.charset.CharacterCodingException) {
                        error("fileType")
                    }
                require('\u0000' !in text) { "fileType" }
                if (format != null) validateData(text, format)
                listOf(text)
            }
            else -> error("fileType")
        }
    progress.beforeSave()
    val title =
        if (!pdf && format != null && !name.endsWith(".$format", true)) "$name.$format" else name
    return addDocument(
        id,
        title,
        if (markdown && !pdf && format == null) "markdown" else "file",
        pages,
    )
}

private fun Library.readPdf(bytes: ByteArray, progress: FileImport): List<String> {
    val scans = mutableListOf<Int>()
    var chars = 0
    val pages =
        PDDocument.load(bytes).use { doc ->
            require(doc.numberOfPages <= 600) { "fileLarge" }
            val stripper = PDFTextStripper()
            MutableList(doc.numberOfPages) { index ->
                progress.checkActive()
                stripper.startPage = index + 1
                stripper.endPage = index + 1
                val embedded = stripper.getText(doc)
                chars += embedded.length
                require(chars <= 2_000_000) { "fileLarge" }
                // Some scans have a selectable page number or header.
                val sparse = embedded.count { it.isLetterOrDigit() } < 40
                if (
                    embedded.isBlank() ||
                        (sparse &&
                            doc.getPage(index).resources?.let { resources ->
                                resources.xObjectNames.any { resources.isImageXObject(it) }
                            } == true)
                )
                    scans.add(index)
                embedded
            }
        }
    if (scans.isEmpty()) return pages
    progress.authorize(scans.map { it + 1 }, pages.size)
    ScanReader(appContext, bytes).use { reader ->
        for (index in scans) {
            val embedded = pages[index]
            val found = progress.recognize(index + 1) { reader.page(index) }
            val text = mergeScanPage(embedded, found)
            chars += text.length - embedded.length
            require(chars <= 2_000_000) { "fileLarge" }
            pages[index] = text
        }
    }
    return pages
}

// A selectable page number "2" is not already represented by "2026" in OCR text.
internal fun mergeScanPage(embedded: String, found: String): String {
    require('\u0000' !in found && '\u0000' !in embedded) { "fileType" }
    fun containsBlock(body: String, part: String) =
        ("\n" + body.trim() + "\n").contains("\n" + part.trim() + "\n")
    return when {
        found.isBlank() || containsBlock(embedded, found) -> embedded
        embedded.isBlank() || containsBlock(found, embedded) -> found
        else -> embedded.trim() + "\n" + found
    }
}
