package com.zz.platform.sd.hr.job

import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.annotation.DatasetType
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.interviewer.InterviewerJobService
import com.zz.platform.sd.hr.interviewer.InterviewerRules
import com.zz.platform.sd.hr.interviewer.InterviewerService
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.noear.solon.annotation.Component

@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="job",datasetIds=["interviewers","saveInterviewers"])
@Component
class JobInterviewerDataset(private val scopes:InterviewerJobService,private val people:InterviewerService):BeanDataset() {
    private fun actor(context:Context):RecruitmentDb.Actor {
        JobAccess.admin(context)
        if(context.zzUrl.buttonId!="configureInterviewers")JobRules.fail("职位面试官配置入口无效",403)
        return com.zz.platform.sd.hr.security.HrAccess.actor(context)
    }
    fun interviewers(context:Context):Any {
        val actor=actor(context);val input=context.getParam("job","interviewers").orEmpty()
        JobRules.rejectUnknown(input,setOf("id"));scopes.requireReady();people.synchronizeRoster(actor)
        val eligible=people.eligibleEmployeeIds()
        val options=RecruitmentDb.query("select id,employee_id,employee_name,enabled,included_rounds::text as included_rounds,excluded_rounds::text as excluded_rounds from hr_interviewer where tenant_id=? and application_id=? order by employee_name,id limit 2001",RecruitmentDb.scope)
        if(options.size>2000)JobRules.fail("面试官数量超过选择上限，请联系管理员整理后重试",413)
        return mapOf("data" to (scopes.detail(JobRules.positiveId(input["id"]))+mapOf("options" to options.map{it+mapOf("value" to it["id"].toString(),"label" to it["employeeName"],"disabled" to (it["enabled"]!=true||JobRules.positiveId(it["employeeId"]) !in eligible),"includedRounds" to InterviewerRules.storedRounds(it["includedRounds"]),"excludedRounds" to InterviewerRules.storedRounds(it["excludedRounds"]))})))
    }
    fun saveInterviewers(context:Context):Any {
        val actor=actor(context)
        return mapOf("data" to scopes.save(context.getParam("job","saveInterviewers").orEmpty(),people.eligibleEmployeeIds(),actor))
    }
}
