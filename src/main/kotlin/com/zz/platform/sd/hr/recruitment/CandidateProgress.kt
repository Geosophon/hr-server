package com.zz.platform.sd.hr.recruitment

/** Candidate-facing wording is independent of internal decisions and audit reasons. */
object CandidateProgress {
    const val ENDED = "本次申请未获录用"
    const val REJECTED = "感谢您对我们的关注与信任。很遗憾，本次申请暂未能继续推进，欢迎您关注其他合适的职位。祝您求职顺利！"
    const val CLOSED = "感谢您的关注与耐心等待。很遗憾，本次申请未获录用，申请已关闭。欢迎您继续关注其他合适的职位，祝您求职顺利！"

    fun message(state: Any?, rejected: Boolean = false): String? = when (state) {
        "not_hired" -> REJECTED
        "closed" -> if (rejected) REJECTED else CLOSED
        else -> null
    }

    fun eventMessage(event: Map<String, Any?>, payload: Map<String, Any?>): String? =
        message(event["toState"], payload["decision"] == "reject" || payload["conclusion"] == "reject")

    fun conclusion(value: Any?): String = if (value == "reject") "本轮面试未能继续推进" else InterviewFlow.conclusion(value)

    fun notice(eventType: Any?, text: Any?): Any? = when {
        eventType == "screen_rejected" -> REJECTED
        eventType == "result_update" && text is String && Regex("^(初面|二面|三面|第\\d+轮面试)被拒绝$").matches(text) -> REJECTED
        else -> text
    }
}
