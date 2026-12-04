package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules

/** The intake channel is independent of editable source descriptions and candidate binding. */
object ApplicationSource {
    const val OFFLINE = "offline"
    const val EMAIL = "email"
    const val WECHAT = "wechat"
    private val values = setOf(OFFLINE, EMAIL, WECHAT)

    fun filter(value: Any?): String? {
        if (value == null || value == "") return null
        if (value !is String || value !in values) JobRules.fail("投递来源无效", 400)
        return value
    }

    fun offline(intakeMetadata: Any?): String =
        if ((intakeMetadata as? Map<*, *>)?.get("collectionChannel") == EMAIL) EMAIL else OFFLINE

    fun resolve(snapshot: Map<String, Any?>): String =
        (snapshot["sourceType"] as? String)?.takeIf { it in values }
            ?: if (offline(snapshot["intakeMetadata"]) == EMAIL) EMAIL
            else if (snapshot["source"] == OFFLINE || snapshot["offlineResumeId"] != null) OFFLINE
            else WECHAT
}
