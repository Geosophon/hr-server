package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.core.dataset.ConditionItem
import com.zz.platform.sd.hr.job.JobRules
import org.anyline.entity.Compare

/** Both management clients use numeric switches; also accept explicit JSON booleans. */
object AppointmentStateFilter {
    fun conditions(showAll: Any?): List<ConditionItem> {
        val enabled = when (showAll) {
            null, false, 0 -> false
            true, 1 -> true
            else -> JobRules.fail("显示所有须为开关值", 400)
        }
        return if (enabled) emptyList() else listOf(
            ConditionItem(var_ = "t1.state", compare = Compare.NOT_IN.code, values = listOf("cancelled", "replaced", "expired"))
        )
    }
}
