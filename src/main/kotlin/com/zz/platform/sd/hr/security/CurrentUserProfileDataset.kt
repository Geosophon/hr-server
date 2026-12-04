package com.zz.platform.sd.hr.security

import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.annotation.DatasetType
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.core.tool.session
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.noear.solon.annotation.Component

/** Only exposes the identity and roles of the authenticated session. */
@Dataset(type = DatasetType.BEAN, applicationId = "hr", modelId = "userProfile", datasetIds = ["detail"])
@Component
class CurrentUserProfileDataset : BeanDataset() {
    fun detail(context: Context): Map<String, Any?> {
        val current = session()
        val userId = current.getSessionUser()?.id?.takeIf { it > 0 } ?: JobRules.fail("请先登录", 401)
        val user = RecruitmentDb.query(getSysDb(), "select id,code,name from zz_user where id=? and status=1", listOf(userId))
            .firstOrNull() ?: JobRules.fail("用户不存在或已停用", 401)
        val roleIds = current.getSessionRoles().orEmpty().distinct()
        val names = if (roleIds.isEmpty()) emptyMap() else RecruitmentDb.query(getSysDb(),
            "select role_id,role_name from zz_role where role_id in (${roleIds.joinToString { "?" }})", roleIds)
            .associate { it["roleId"].toString() to it["roleName"]?.toString()?.takeIf(String::isNotBlank) }
        return user + mapOf("roleIds" to roleIds, "roleNames" to roleIds.map { names[it] ?: it })
    }
}
