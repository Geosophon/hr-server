package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import java.math.BigDecimal

object ApplicationScoreFilter {
    fun bounds(minValue: Any?, maxValue: Any?): Map<String, BigDecimal?> {
        fun bound(value: Any?): BigDecimal? {
            if (value == null || value is String && value.isBlank()) return null
            return ScreeningScores.score(if (value is String) value.trim() else value)
        }
        val min = bound(minValue)
        val max = bound(maxValue)
        if (min != null && max != null && min > max) JobRules.fail("初筛最低分不能高于最高分", 400)
        return mapOf("scoreMin" to min, "scoreMax" to max).filterValues { it != null }
    }
}
