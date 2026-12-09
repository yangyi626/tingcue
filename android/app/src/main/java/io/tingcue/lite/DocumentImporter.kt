package io.tingcue.lite

import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper

internal fun Library.importDocument(bytes: ByteArray, name: String, mime: String?): String {
    val pages =
        when {
            bytes.take(5).toByteArray().toString(Charsets.US_ASCII) == "%PDF-" ->
                PDDocument.load(bytes).use { doc ->
                    require(doc.numberOfPages <= 600) { "fileLarge" }
                    var chars = 0
                    val stripper = PDFTextStripper()
                    (1..doc.numberOfPages).map { page ->
                        stripper.startPage = page
                        stripper.endPage = page
                        stripper.getText(doc).also {
                            chars += it.length
                            require(chars <= 2_000_000) { "fileLarge" }
                        }
                    }
                }
            name.endsWith(".txt", true) || mime == "text/plain" ->
                listOf(bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF"))
            else -> error("fileType")
        }
    return addDocument(Library.fileId(bytes), name, "file", pages)
}
