package com.zz.platform.sd.hr.digest

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.logging.FailureLog
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.jsoup.Jsoup
import org.noear.solon.annotation.Component
import org.noear.solon.annotation.Destroy
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.net.*
import java.net.http.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

@Component
class AiDigestSources {
    data class Entry(val externalId: String, val url: String, val title: String, val published: Instant, val text: String)
    private data class Response(val status: Int, val bytes: ByteArray, val etag: String?, val modified: String?)
    private class Rejected(val status: Int, val retrySeconds: Long) : RuntimeException()
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NEVER).build()
    private val deadlines = Executors.newSingleThreadScheduledExecutor { Thread(it, "ai-digest-http-deadline").apply { isDaemon = true } }
    @Destroy fun close() { http.close(); deadlines.shutdownNow() }

    companion object {
        val hosts = setOf("openai.com", "deepmind.google", "blog.google", "huggingface.co", "api.github.com", "github.com", "arxiv.org", "export.arxiv.org")
        val initial = listOf(
            listOf("openai", "OpenAI", "https://openai.com/news/rss.xml", "rss"),
            listOf("deepmind", "DeepMind", "https://deepmind.google/blog/rss.xml", "rss"),
            listOf("google_ai", "Google AI", "https://blog.google/innovation-and-ai/technology/ai/rss/", "rss"),
            listOf("huggingface", "Hugging Face", "https://huggingface.co/blog/feed.xml", "rss"),
            listOf("transformers", "Transformers Releases", "https://api.github.com/repos/huggingface/transformers/releases?per_page=30", "github"),
            listOf("arxiv", "arXiv", "https://export.arxiv.org/api/query?search_query=cat%3Acs.AI&start=0&max_results=40&sortBy=submittedDate&sortOrder=descending", "atom")
        )
        fun allowed(value: String, resolve: Boolean = true): URI {
            val uri = try { URI(value) } catch (_: Exception) { JobRules.fail("资讯来源地址无效", 400) }
            if (uri.scheme != "https" || uri.host !in hosts || uri.userInfo != null || uri.port !in setOf(-1, 443)) JobRules.fail("资讯来源域名无效", 400)
            if (resolve && InetAddress.getAllByName(uri.host).any { it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress || it.isSiteLocalAddress || it.isMulticastAddress || (it.address.size == 16 && (it.address[0].toInt() and 0xfe) == 0xfc) }) JobRules.fail("资讯来源解析地址无效", 400)
            return uri
        }
        fun date(value: String): Instant? = runCatching { Instant.parse(value) }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull()
        fun parse(bytes: ByteArray, adapter: String): List<Entry> {
            if (adapter == "github") {
                val rows = RecruitmentDb.json.readValue(bytes, List::class.java)
                return rows.mapNotNull { raw ->
                    val row = RecruitmentDb.jsonMap(raw)
                    if (row["draft"] == true || row["prerelease"] == true) return@mapNotNull null
                    val published = date(row["published_at"].toString()) ?: return@mapNotNull null
                    Entry(row["id"].toString(), row["html_url"].toString(), row["name"]?.toString().orEmpty().ifBlank { row["tag_name"].toString() }, published, row["body"]?.toString().orEmpty())
                }
            }
            val factory = DocumentBuilderFactory.newInstance()
            factory.isNamespaceAware = true
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
            val document = factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
            val nodes = document.getElementsByTagNameNS("*", if (adapter == "atom") "entry" else "item")
            fun text(element: Element, tag: String): String = element.getElementsByTagNameNS("*", tag).item(0)?.textContent.orEmpty().trim()
            return (0 until nodes.length.coerceAtMost(2000)).mapNotNull { index ->
                val node = nodes.item(index) as Element
                val published = date(text(node, if (adapter == "atom") "published" else "pubDate")) ?: return@mapNotNull null
                val url = if (adapter == "atom") {
                    val links = node.getElementsByTagNameNS("*", "link")
                    (0 until links.length).map { links.item(it) as Element }.firstOrNull { it.getAttribute("rel") in setOf("", "alternate") }?.getAttribute("href").orEmpty().replace("http://arxiv.org/", "https://arxiv.org/")
                } else text(node, "link")
                val body = if (adapter == "atom") text(node, "summary") else text(node, "encoded").ifBlank { text(node, "description") }
                val content = Jsoup.parse(body).text()
                Entry(text(node, if (adapter == "atom") "id" else "guid").ifBlank { url }, url, text(node, "title"), published, content)
            }
        }
    }

    private fun get(value: String, maximum: Int, etag: String? = null, modified: String? = null): Response {
        var uri = allowed(value)
        repeat(4) { redirect ->
            val builder = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(18)).header("User-Agent", "HR-AI-Digest/1.0").header("Accept", "application/rss+xml, application/atom+xml, application/json, text/html, text/xml")
            if (!etag.isNullOrBlank()) builder.header("If-None-Match", etag)
            if (!modified.isNullOrBlank()) builder.header("If-Modified-Since", modified)
            val response = http.send(builder.GET().build(), HttpResponse.BodyHandlers.ofInputStream())
            if (response.statusCode() in setOf(301, 302, 303, 307, 308)) {
                response.body().close()
                if (redirect == 3) JobRules.fail("资讯来源重定向次数过多", 502)
                uri = allowed(uri.resolve(response.headers().firstValue("location").orElse("")).toString())
            } else {
                val timeout = deadlines.schedule({ response.body().close() }, 18, TimeUnit.SECONDS)
                try {
                    val bytes = response.body().use { it.readNBytes(maximum + 1) }
                    if (bytes.size > maximum) JobRules.fail("资讯来源响应超过大小限制", 502)
                    if (response.statusCode() != 304 && response.statusCode() !in 200..299) throw Rejected(response.statusCode(), response.headers().firstValue("retry-after").orElse("3600").toLongOrNull()?.coerceIn(60, 21600) ?: 3600)
                    return Response(response.statusCode(), bytes, response.headers().firstValue("etag").orElse(null), response.headers().firstValue("last-modified").orElse(null))
                } finally { timeout.cancel(false) }
            }
        }
        error("unreachable")
    }

    internal fun claim(code: String, force: Boolean): Map<String, Any?>? = RecruitmentDb.tx { db ->
        // New sources must be collected immediately, including legacy seeds written in local time.
        val row = RecruitmentDb.query(db, """
            select * from hr_ai_digest_source
            where tenant_id=? and application_id=? and code=? and enabled=true
              and (lease_until is null or lease_until<?)
              and (state='pending' or next_poll_at<=? or (?=true and state='ready' and last_success_at<?))
            for update skip locked
        """.trimIndent(), RecruitmentDb.scope + listOf(code, RecruitmentDb.now(), RecruitmentDb.now(), force, RecruitmentDb.now().minusMinutes(5))).firstOrNull() ?: return@tx null
        val token = UUID.randomUUID().toString()
        RecruitmentDb.update(db, "hr_ai_digest_source", JobRules.positiveId(row["id"]), mapOf("leaseToken" to token, "leaseUntil" to RecruitmentDb.now().plusMinutes(10)), RecruitmentDb.system)
        row + ("leaseToken" to token)
    }

    fun collect(force: Boolean = false) {
        for (source in initial) {
            val claimed = claim(source[0], force) ?: continue
            val id = JobRules.positiveId(claimed["id"])
            try {
                val response = get(source[2], 2 * 1024 * 1024, claimed["etag"]?.toString(), claimed["lastModified"]?.toString())
                if (response.status != 304) {
                    val now = Instant.now()
                    val entries = parse(response.bytes, source[3]).filter { it.published >= now.minus(Duration.ofHours(72)) && it.published <= now && it.title.isNotBlank() }.sortedByDescending { it.published }.take(40)
                    var bodyReads = 0
                    for (entry in entries) {
                        try {
                            allowed(entry.url)
                            if (RecruitmentDb.query("select id from hr_ai_digest_candidate where tenant_id=? and application_id=? and source_id=? and external_id=?", RecruitmentDb.scope + listOf(id, entry.externalId.take(1000))).isNotEmpty()) continue
                            var content = entry.text
                            if (content.length < 300 && bodyReads < 1 && source[3] != "github" && source[3] != "atom") {
                                bodyReads++
                                val page = Jsoup.parse(get(entry.url, 1024 * 1024).bytes.decodeToString())
                                page.select("script,style,nav,header,footer,aside").remove()
                                content = (page.selectFirst("article") ?: page.selectFirst("main") ?: page.body()).text()
                            }
                            content = content.take(16000)
                            if (content.length < 80) continue
                            RecruitmentDb.tx { db ->
                                val owner = RecruitmentDb.row(db, "hr_ai_digest_source", id, "lease_token", true)
                                if (owner["leaseToken"] != claimed["leaseToken"]) return@tx
                                val external = entry.externalId.take(1000)
                                val old = RecruitmentDb.query(db, "select id from hr_ai_digest_candidate where tenant_id=? and application_id=? and source_id=? and external_id=?", RecruitmentDb.scope + listOf(id, external)).firstOrNull()
                                if (old == null) RecruitmentDb.insert(db, "hr_ai_digest_candidate", mapOf("sourceId" to id, "externalId" to external, "canonicalUrl" to entry.url.take(1000), "title" to entry.title.take(500), "sourceName" to source[1], "publishedAt" to LocalDateTime.ofInstant(entry.published, ZoneOffset.UTC), "content" to content, "contentHash" to AiDigestRules.hash(content)), RecruitmentDb.system)
                            }
                        } catch (e: Exception) { FailureLog.warn("digest.source.entry.failed", e, "sourceId" to id) }
                    }
                }
                RecruitmentDb.tx { db -> RecruitmentDb.updateWhere(db, "hr_ai_digest_source", mapOf("state" to "ready", "errorMessage" to null, "etag" to response.etag, "lastModified" to response.modified, "lastSuccessAt" to RecruitmentDb.now(), "nextPollAt" to RecruitmentDb.now().plusHours(1), "leaseToken" to null, "leaseUntil" to null), "id=? and lease_token=?", listOf(id, claimed["leaseToken"]), RecruitmentDb.system) }
            } catch (e: Exception) {
                FailureLog.warn("digest.source.failed", e, "sourceId" to id)
                val message = if (e is Rejected) "来源HTTP ${e.status}，已安排退避" else "来源读取失败，已安排重试"
                val seconds = (e as? Rejected)?.retrySeconds ?: 3600
                RecruitmentDb.tx { db -> RecruitmentDb.updateWhere(db, "hr_ai_digest_source", mapOf("state" to "failed", "errorMessage" to message, "nextPollAt" to RecruitmentDb.now().plusSeconds(seconds), "leaseToken" to null, "leaseUntil" to null), "id=? and lease_token=?", listOf(id, claimed["leaseToken"]), RecruitmentDb.system) }
            }
        }
    }
}
