package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.annotation.DatasetType
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.security.HrAccess
import org.noear.solon.annotation.Component

@Dataset(type = DatasetType.BEAN, applicationId = "hr", modelId = "resumeShare", datasetIds = ["preview", "recipients", "create", "mine", "revoke", "resend"])
@Component
class ResumeShareDataset(private val service: ResumeShareService) : BeanDataset() {
    fun preview(c: Context): Any = mapOf("data" to service.preview(c.zzUrl.menuId, c.getParam("resumeShare", "preview").orEmpty(), HrAccess.actor(c)))
    fun recipients(c: Context): Any = mapOf("data" to service.recipients(c.getParam("resumeShare", "recipients").orEmpty(), HrAccess.actor(c)))
    fun create(c: Context): Any = mapOf("data" to service.create(c.zzUrl.menuId, c.getParam("resumeShare", "create").orEmpty(), HrAccess.actor(c)))
    fun resend(c: Context): Any = mapOf("data" to service.resend(c.zzUrl.menuId, c.getParam("resumeShare", "resend").orEmpty(), HrAccess.actor(c)))
    fun mine(c: Context): Any = mapOf("data" to service.mine(c.getParam("resumeShare", "mine").orEmpty(), HrAccess.actor(c)))
    fun revoke(c: Context): Any = mapOf("data" to service.revoke(c.getParam("resumeShare", "revoke").orEmpty(), HrAccess.actor(c)))
}
