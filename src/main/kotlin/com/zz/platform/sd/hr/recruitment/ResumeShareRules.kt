package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64

object ResumeShareRules {
    const val EVENT = "resume_snapshot_shared"
    val menus = setOf("applicationList", "resumePool", "interviewTaskList")
    private val tokenPattern = Regex("[A-Za-z0-9_-]{43}")
    fun token() = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
    fun validToken(value: String) = tokenPattern.matches(value)
    fun publicPath(path: String) = path.startsWith("resume-shares/") && validToken(path.removePrefix("resume-shares/"))
    fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    fun active(row: Map<String, Any?>, now: LocalDateTime = RecruitmentDb.now()) = row["revokedAt"] == null && RecruitmentDb.instant(row["expiresAt"]) > now
    fun base(value: String): String {
        val uri = try { URI(value) } catch (_: Exception) { JobRules.fail("简历分享公开地址无效", 503) }
        if (uri.scheme != "https" || uri.host == null || uri.userInfo != null || uri.query != null || uri.fragment != null || uri.path.orEmpty().contains(".."))
            JobRules.fail("请配置本环境的 HTTPS 简历分享后端地址", 503)
        return value.trimEnd('/')
    }
    fun ids(raw: Any?): List<Long> {
        val values = raw as? List<*> ?: JobRules.fail("请选择内部接收人", 400)
        if (values.isEmpty() || values.size > 50) JobRules.fail("每次请选择1至50位内部接收人", 400)
        return values.map { JobRules.positiveId(it, "接收人") }.distinct().sorted()
    }
}

/** Sanitise before storage and rendering, including contact occurrences in experience text. */
object ResumeShareMasking {
    const val VERSION = "v1"
    private val email = Regex("(?i)[a-z0-9.!#$%&'*+/=?^_`{|}~-]+@[a-z0-9-]+(?:\\.[a-z0-9-]+)+")
    private val numbers = Regex("(?<![\\d*])(?:\\+?\\d[ \\t().-]*){7,16}(?!\\d)")
    private val contact = Regex("(?i)(?:微信号?|微\\s*信|wechat|weixin|v信|vx|qq|skype|telegram|whatsapp|联系方式|联系电话|联系人|手机|电话|邮箱|email|e-mail|mobile|telephone|contact)\\s*[:：=]?\\s*[^\\s，,；;。<>]+")
    private val links = Regex("(?i)(?:https?://|www\\.|mailto:|tel:|weixin:|data:)[^\\s<>，；]+")
    private val hiddenKey = Regex("(?i).*(?:wechat|weixin|qq|skype|telegram|whatsapp|contact|website|url|link|image|photo|avatar|asset|file|qrcode|二维码|微信|联系方式|联系地址|住址|address|证件|身份证|idcard|passport).*" )
    fun text(raw: String): String {
        var value = Normalizer.normalize(raw, Normalizer.Form.NFKC).replace(Regex("[\\p{Cf}]"), "")
        value = links.replace(value, "[链接已隐藏]")
        value = email.replace(value) { match -> match.value.take(1) + "***@***" }
        value = numbers.replace(value) { match ->
            if (Regex("\\d{4}[-.]\\d{1,2}[-.]\\d{1,2}\\s*").matches(match.value)) return@replace match.value
            val digits = match.value.filter(Char::isDigit)
            if (digits.length == 11 && digits.startsWith('1')) digits.take(3) + "****" + digits.takeLast(4) else "[号码已隐藏]"
        }
        return contact.replace(value, "[联系方式已隐藏]")
    }
    fun clean(value: Any?, field: String = "", depth: Int = 0): Any? {
        if (depth > 7) return null
        if (hiddenKey.matches(field)) return "[已隐藏]"
        if (Regex("(?i).*(phone|mobile|telephone|手机|电话).*").matches(field)) {
            val digits = value?.toString().orEmpty().filter(Char::isDigit)
            return if (digits.length == 11 && digits.startsWith('1')) digits.take(3) + "****" + digits.takeLast(4) else "[号码已隐藏]"
        }
        if (Regex("(?i).*(email|邮箱).*").matches(field)) return "[邮箱已隐藏]"
        return when (value) {
            is Map<*, *> -> value.entries.take(50).associate { (k, v) -> text(k.toString()).take(64) to clean(v, k.toString(), depth + 1) }
            is List<*> -> value.take(50).map { clean(it, field, depth + 1) }
            is String -> text(value.take(12000))
            is Number, is Boolean -> text(value.toString())
            else -> null
        }
    }
    fun snapshot(raw: Map<String, Any?>): Map<String, Any?> {
        val data = RecruitmentDb.jsonMap(raw["resumeData"])
        val parts = com.zz.platform.sd.hr.ai.ResumeSections.names + ("otherInfo" to "其它信息")
        val known = mutableSetOf<String>()
        fun collect(value: Any?, key: String = "") {
            when (value) {
                is Map<*, *> -> value.forEach { (k, v) -> collect(v, k.toString()) }
                is List<*> -> value.forEach { collect(it, key) }
                is String -> if (Regex("(?i).*(phone|mobile|telephone|email|wechat|weixin|qq|contact|微信|邮箱|电话|手机).*").matches(key) && value.length in 3..256)
                    known.add(Normalizer.normalize(value, Normalizer.Form.NFKC))
            }
        }
        collect(data)
        fun scrub(value: Any?): Any? = when (value) {
            is Map<*, *> -> value.entries.associate { (k, v) -> k.toString() to scrub(v) }
            is List<*> -> value.map(::scrub)
            is String -> known.sortedByDescending { it.length }.fold(value) { result, secret -> result.replace(secret, "[联系方式已隐藏]", ignoreCase = true) }
            else -> value
        }
        val result = linkedMapOf("name" to text(RecruitmentDb.jsonMap(raw["profile"])["name"]?.toString().orEmpty()),
            "jobTitle" to text(RecruitmentDb.jsonMap(raw["job"])["title"]?.toString().orEmpty()),
            "sections" to if (data.isEmpty()) mapOf("简历资料" to text(raw["resumeText"]?.toString().orEmpty()))
                else parts.entries.associate { (key, label) -> label to clean(data[key]) })
        return RecruitmentDb.jsonMap(scrub(result))
    }
}

object ResumeShareHtml {
    fun escape(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
    private val labels = mapOf("name" to "姓名", "gender" to "性别", "phone" to "电话", "mobile" to "手机号", "email" to "邮箱", "school" to "学校", "major" to "专业", "degree" to "学历", "company" to "公司", "position" to "岗位", "startDate" to "开始时间", "endDate" to "结束时间", "description" to "说明", "responsibilities" to "职责", "achievements" to "成果", "role" to "角色", "technologies" to "技术", "location" to "地点", "salaryExpectation" to "薪资期望", "selfEvaluation" to "自我评价", "notes" to "备注", "title" to "名称", "availability" to "到岗时间", "targetJob" to "目标岗位")
    private fun value(raw: Any?): String = when (raw) {
        is Map<*, *> -> raw.entries.filter { it.value != null && it.value.toString().isNotBlank() }.joinToString("") { (k, v) -> "<div class=\"field\"><strong>${escape(labels[k.toString()] ?: k.toString())}</strong>${value(v)}</div>" }
        is List<*> -> raw.joinToString("") { "<div class=\"item\">${value(it)}</div>" }
        null -> ""
        else -> "<span>${escape(raw.toString())}</span>"
    }
    fun body(snapshot: Map<String, Any?>): String = "<header><h1>${escape(snapshot["name"].toString().ifBlank { "简历快照" })}</h1><p>${escape(snapshot["jobTitle"].toString())}</p><p class=\"muted\">联系方式已脱敏 · 仅供招聘沟通使用</p></header>" +
        (snapshot["sections"] as Map<*, *>).entries.filter { value(it.value).isNotBlank() }.joinToString("") { (k, v) -> "<section><h2>${escape(k.toString())}</h2>${value(v)}</section>" }
    private fun stamp(value: Any?) = (if(value is LocalDateTime)value else RecruitmentDb.instant(value)).atOffset(ZoneOffset.UTC).atZoneSameInstant(java.time.ZoneId.of("Asia/Shanghai")).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
    const val STYLE = "*{box-sizing:border-box}body{margin:0;background:#f2f3f5;color:#323233;font:15px/1.8 system-ui,sans-serif}main{max-width:860px;margin:24px auto;padding:24px;background:#fff;border-radius:12px;overflow-wrap:anywhere}h1{font-size:24px;margin:0}h2{font-size:17px;border-bottom:1px solid #e2e8f0;padding-bottom:8px;color:#1951c1}section{margin-top:24px}.field{margin:6px 0}.field>strong{display:block;color:#64748b;font-size:13px}.item{padding:8px 0;border-bottom:1px solid #f1f5f9}span{white-space:pre-wrap}.muted,footer{font-size:13px;color:#64748b}footer{margin-top:24px}#menu-error{display:none}@media(max-width:600px){main{margin:0;padding:18px;border-radius:0}}"
    fun document(body: String, found: Any?, expires: Any?, nonce: String, menuScript: String = ""): String = "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><meta name=\"robots\" content=\"noindex,nofollow,noarchive\"><title>简历快照</title><style nonce=\"$nonce\">$STYLE</style></head><body><main id=\"snapshot\">$body<footer>快照时间：${stamp(found)}（北京时间）<br>有效期至：${stamp(expires)}（北京时间）</footer></main><p id=\"menu-error\">企微页面菜单初始化失败，请刷新重试。</p>$menuScript</body></html>"
    fun unavailable() = "<!doctype html><html lang=\"zh-CN\"><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>分享已失效</title><p>此简历分享已失效或不可用，请联系分享人。</p></html>"
}
