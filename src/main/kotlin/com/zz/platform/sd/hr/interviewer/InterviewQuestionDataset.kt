package com.zz.platform.sd.hr.interviewer

import com.zz.platform.sd.core.annotation.*
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.security.HrAccess
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.noear.solon.annotation.Component

@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="interviewQuestion",datasetIds=["workspace","saveDraft","generate","status","confirm"])
@Component
class InterviewQuestionDataset(private val service: InterviewQuestionService): BeanDataset() {
    private fun run(c:Context, action:String):Any = mapOf("data" to service.execute(action,c.getParam("interviewQuestion",action).orEmpty(),InterviewerAccess.actor(c,false)))
    fun workspace(c:Context)=run(c,"workspace")
    fun saveDraft(c:Context)=run(c,"saveDraft")
    fun generate(c:Context)=run(c,"generate")
    fun status(c:Context)=run(c,"status")
    fun confirm(c:Context)=run(c,"confirm")
}

/** Read-only bank API: creation belongs exclusively to the confirmation transaction. */
@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="interviewQuestionBank",datasetIds=["list","jobs","detail"])
@Component
class InterviewQuestionBankDataset: BeanDataset() {
    private fun access(c:Context) { if(c.zzUrl.menuId!="interviewQuestionBank")JobRules.fail("题库入口无效",403);HrAccess.requireEmployee(HrAccess.actor(c));if(!InterviewQuestionService.ready(RecruitmentDb.db()))JobRules.fail("面试题库尚未完成数据库升级",503) }
    private fun display(row:Map<String,Any?>)=row.filterKeys{it !in setOf("jobId","jobTitle","jobVersionId")}+mapOf("job" to mapOf("id" to row["jobId"],"title" to row["jobTitle"],"versionId" to row["jobVersionId"]))
    fun jobs(c:Context):Any {access(c);JobRules.rejectUnknown(c.getParam("interviewQuestionBank","jobs").orEmpty(),emptySet());return mapOf("data" to RecruitmentDb.query("select distinct job_id as value,job_title as label from hr_interview_question_bank where tenant_id=? and application_id=? order by label,value",RecruitmentDb.scope))}
    fun detail(c:Context):Any {access(c);val p=c.getParam("interviewQuestionBank","detail").orEmpty();JobRules.rejectUnknown(p,setOf("id"));return mapOf("data" to display(RecruitmentDb.row(RecruitmentDb.db(),"hr_interview_question_bank",JobRules.positiveId(p["id"]),"id,job_id,job_title,job_version_id,text,reference,dimension,difficulty,seconds,founder_name,found_time")))}
    fun list(c:Context):Any {access(c);return mapOf("data" to query(c.getParam("interviewQuestionBank","list").orEmpty()))}
    internal fun query(p:Map<String,Any?>):Map<String,Any?> {
        JobRules.rejectUnknown(p,setOf("keyword","jobId","difficulty","dimension","page","pageSize"))
        val filters=mutableListOf("tenant_id=?","application_id=?");val values=RecruitmentDb.scope.toMutableList<Any?>()
        val keyword=RecruitmentRules.text(p,"keyword",120)
        if(keyword.isNotBlank()){filters+="(text ilike ? or reference ilike ?)";values+="%$keyword%";values+="%$keyword%"}
        if(!p["jobId"]?.toString().isNullOrBlank()){filters+="job_id=?";values+=JobRules.positiveId(p["jobId"])}
        for((field,allowed) in mapOf("difficulty" to InterviewQuestionRules.difficulties,"dimension" to InterviewQuestionRules.dimensions))if(!p[field]?.toString().isNullOrBlank()){
            if(p[field] !in allowed)JobRules.fail("题库筛选值无效",400);filters+="$field=?";values+=p[field]
        }
        val page=JobRules.integer(p["page"]?:1,"页码",1,10000);val size=JobRules.integer(p["pageSize"]?:20,"每页条数",1,100)
        val where=filters.joinToString(" and ");val total=RecruitmentDb.query("select count(*) as n from hr_interview_question_bank where $where",values).single()["n"]
        val navi=org.anyline.entity.DefaultPageNavi().apply{scope(((page-1)*size).toLong(),(page*size-1).toLong())}
        val rows=RecruitmentDb.db().selects("select id,job_id,job_title,job_version_id,text,dimension,difficulty,seconds,founder_name,found_time from hr_interview_question_bank where $where order by found_time desc,id desc",com.zz.platform.sd.core.db.configs{params(*values.toTypedArray());setPageNavi(navi)}).map{row->
            display(row.entries.associate{(key,value)->val column=key.lowercase();Regex("_([a-z])").replace(column){it.groupValues[1].uppercase()} to RecruitmentDb.normalizeValue(column,value)})
        }
        return mapOf("rows" to rows,"total" to total,"page" to page,"pageSize" to size)
    }
}
