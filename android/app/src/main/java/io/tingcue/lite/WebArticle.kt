// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup

/** Fetch public pages independently of the authenticated agent and the WebView. */
internal object WebArticle {
    fun publicAddress(address: InetAddress): Boolean {
        if (
            address.isAnyLocalAddress ||
                address.isLoopbackAddress ||
                address.isLinkLocalAddress ||
                address.isSiteLocalAddress ||
                address.isMulticastAddress
        )
            return false
        val b = address.address.map { it.toInt() and 255 }
        if (b.size == 16) {
            // Global unicast only. Exclude transition and documentation prefixes.
            return b[0] in 32..63 &&
                !(b[0] == 32 &&
                    (b[1] == 2 || b[1] == 1 && (b[2] < 2 || (b[2] == 13 && b[3] == 184))))
        }
        return b[0] in 1..223 &&
            !(b[0] == 100 && b[1] in 64..127) &&
            !(b[0] == 192 && b[1] in listOf(0, 88)) &&
            !(b[0] == 198 && (b[1] in 18..19 || b[1] == 51 && b[2] == 100)) &&
            !(b[0] == 203 && b[1] == 0 && b[2] == 113)
    }

    private val client =
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        val addresses = Dns.SYSTEM.lookup(hostname)
                        if (addresses.isEmpty() || addresses.any { !publicAddress(it) })
                            throw UnknownHostException()
                        return addresses
                    }
                }
            )
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()

    private val privateParameter =
        Regex(
            """(?i)(?:access_token|refresh_token|token|api[_-]?key|password|passwd|signature|sig|x-amz-signature|x-goog-signature|authorization|sessionid)"""
        )

    fun validate(input: String): HttpUrl {
        val url = input.trim().toHttpUrlOrNull() ?: error("linkInvalid")
        val host = url.host.trimEnd('.')
        require(
            url.isHttps &&
                url.port == 443 &&
                url.username.isEmpty() &&
                url.password.isEmpty() &&
                url.queryParameterNames.none(privateParameter::matches) &&
                url.toString().length <= 2048 &&
                '.' in host &&
                ':' !in host &&
                host.any { it in 'a'..'z' } &&
                !host.endsWith(".local") &&
                !host.endsWith(".localhost")
        ) {
            "linkInvalid"
        }
        return url.newBuilder().fragment(null).build()
    }

    data class Article(val title: String, val text: String)

    fun parse(bytes: ByteArray, charset: String?, url: HttpUrl): Article {
        val html = Jsoup.parse(bytes.inputStream(), charset, url.toString())
        html
            .select(
                "script,style,nav,iframe,noscript,aside,footer,form,button,svg,template,[hidden],[aria-hidden=true]"
            )
            .remove()
        val body = html.selectFirst("article") ?: html.selectFirst("main") ?: html.body()
        // wholeText preserves inline spacing but joins adjacent HTML blocks without a break.
        body.select("p,li,div,section,blockquote,h1,h2,h3,h4,h5,h6,pre,tr").forEach {
            it.before(org.jsoup.nodes.TextNode("\n"))
            it.after(org.jsoup.nodes.TextNode("\n"))
        }
        body.select("td,th").forEach { it.after(org.jsoup.nodes.TextNode("\t")) }
        val text =
            body
                .wholeText()
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .joinToString("\n")
        require(text.count { it.isLetterOrDigit() } >= 24) { "noText" }
        val title = (body.selectFirst("h1")?.text() ?: html.title()).ifBlank { url.host }
        // Do not persist tracking parameters, fragments or signed query strings.
        return Article(title, url.newBuilder().query(null).build().toString() + "\n\n" + text)
    }

    fun fetch(input: String, token: Generation): Article {
        var url = validate(input)
        repeat(4) {
            check(!token.cancelled) { "importCancelled" }
            val call =
                client.newCall(Request.Builder().url(url).header("Accept", "text/html").build())
            token.bind(call)
            call.execute().use { response ->
                if (response.isRedirect) {
                    val target =
                        response.header("Location")?.let { url.resolve(it) } ?: error("linkInvalid")
                    url = validate(target.toString())
                } else {
                    check(response.isSuccessful) { "linkFailed" }
                    val body = response.body ?: error("linkFailed")
                    require(body.contentType()?.subtype == "html") { "linkFailed" }
                    val limit = 2L * 1024 * 1024
                    require(body.contentLength() <= limit && !body.source().request(limit + 1)) {
                        "linkFailed"
                    }
                    return parse(body.bytes(), body.contentType()?.charset()?.name(), url)
                }
            }
        }
        error("linkFailed")
    }
}
