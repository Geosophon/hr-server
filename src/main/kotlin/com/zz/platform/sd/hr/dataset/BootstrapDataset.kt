package com.zz.platform.sd.hr.dataset

import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.annotation.DatasetType
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.db.getDb
import com.zz.platform.sd.core.holder.PlatformHolder
import com.zz.platform.sd.core.model.Context
import org.noear.solon.annotation.Component

@Dataset(type = DatasetType.BEAN, applicationId = "hr", modelId = "bootstrap", datasetIds = ["status", "portal"])
@Component
class BootstrapDataset : BeanDataset() {
    fun status(context: Context): Any {
        val db = getDb()
        val identity = db.selects("select current_user as db_user, current_schema() as db_schema").getRow(0)
        return mapOf("applicationId" to "hr", "tenantId" to PlatformHolder.getTenant(),
            "databaseUser" to identity.getString("db_user"), "databaseSchema" to identity.getString("db_schema"),
            "deploymentMode" to "MIXED", "recruitmentEnabled" to org.noear.solon.Solon.cfg().getBool("hr.recruitment.enabled",false), "jobBrowsingEnabled" to true)
    }

    fun portal(context: Context): Any = mapOf("title" to "智子HR招聘系统", "applicationId" to "hr",
        "recruitmentEnabled" to org.noear.solon.Solon.cfg().getBool("hr.recruitment.enabled",false), "jobBrowsingEnabled" to true, "message" to "欢迎查看招聘职位并投递简历。")
}
