package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.digest.AiDigestSources
import kotlin.test.*

class AiDigestSourceTest {
    @Test fun rssAtomAndReleasePreserveOriginalTimeAndText() {
        val rss = """<rss><channel><item><guid>one</guid><title>Model</title><link>https://openai.com/news/a/</link><pubDate>Thu, 05 Nov 2026 17:00:00 GMT</pubDate><description><![CDATA[<p>Actual source <b>facts</b></p>]]></description></item></channel></rss>"""
        val item = AiDigestSources.parse(rss.toByteArray(), "rss").single()
        assertEquals("2026-11-05T17:00:00Z", item.published.toString())
        assertEquals("Actual source facts", item.text)
        val atom = """<feed xmlns="http://www.w3.org/2005/Atom"><entry><id>paper1</id><title>Paper</title><published>2026-11-05T17:00:00Z</published><summary>Original abstract</summary><link rel="alternate" href="http://arxiv.org/abs/2611.12345"/></entry></feed>"""
        assertEquals("https://arxiv.org/abs/2611.12345", AiDigestSources.parse(atom.toByteArray(), "atom").single().url)
        val release = """[{"id":1,"name":"Release","html_url":"https://github.com/huggingface/transformers/releases/tag/v1","published_at":"2026-11-05T17:00:00Z","body":"Source release notes","draft":false,"prerelease":false}]"""
        assertEquals("1", AiDigestSources.parse(release.toByteArray(), "github").single().externalId)
    }
    @Test fun unsafeAddressesAndExternalEntitiesAreRejected() {
        for (url in listOf("http://openai.com/x", "https://localhost/", "https://evil.example/", "https://openai.com:444/", "https://user:pass@openai.com/")) assertFailsWith<ZZException> { AiDigestSources.allowed(url, false) }
        assertEquals("openai.com", AiDigestSources.allowed("https://openai.com/news/rss.xml", false).host)
        assertFails { AiDigestSources.parse("""<!DOCTYPE rss [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><rss><channel>&xxe;</channel></rss>""".toByteArray(), "rss") }
    }
}
