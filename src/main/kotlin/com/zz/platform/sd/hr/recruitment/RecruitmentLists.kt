package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.core.annotation.*
import com.zz.platform.sd.core.dataset.*
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.annotation.Component

abstract class RecruitmentList(private val key:String):SqlDataset(){
 private val currentActor=ThreadLocal<RecruitmentDb.Actor>()
 private val currentOrder=ThreadLocal<List<String>>()
 private val currentVisibility=ThreadLocal<List<ConditionItem>>()
 private val currentStages=ThreadLocal<List<String>>()
 override fun execute(context:Context):Any? {
  val actor=RecruitmentAccess.admin(context)
  val input=context.getParam("recruitment",key).orEmpty()
  val allowed=setOf("page","pageSize","requireConfig","keyword","state","roundNo")
  JobRules.rejectUnknown(input,allowed+when(key){"applications"->setOf("sorts","sourceType","scoreMin","scoreMax","location","isReferral","referrerName","collectorName","showAll");"appointments"->setOf("showAll");else->emptySet()})
  val visibility=when(key){
   "applications"->ApplicationStateFilter.visibility(input["showAll"])
   "appointments"->AppointmentStateFilter.conditions(input["showAll"])
   else->emptyList()
  }
  val order=if(key=="applications")ApplicationSort.order(input["sorts"])else null
  val stages=if(key=="applications")ApplicationStateFilter.normalize(input["state"])else emptyList()
  // Consume sorts here: the SQL executor must only receive ordinary filter parameters.
  val p=if(key=="applications")(input-setOf("sorts","scoreMin","scoreMax","isReferral","referrerName","state"))+("location" to RecruitmentRules.text(input,"location",120))+("collectorName" to RecruitmentRules.text(input,"collectorName",120))+ApplicationScoreFilter.bounds(input["scoreMin"],input["scoreMax"])+ApplicationReferralFilter.fields(input)else input.also{RecruitmentRules.text(it,"state",60)}
  if(key=="applications")ApplicationSource.filter(p["sourceType"])
  RecruitmentRules.text(p,"keyword",120)
  if(p["roundNo"]!=null)JobRules.integer(p["roundNo"],"面试轮次",1,10000)
  context.param["recruitment.$key"]=(p-"showAll")+mapOf("page" to JobRules.integer(p["page"]?:1,"页码",1,10000),"pageSize" to JobRules.integer(p["pageSize"]?:20,"每页条数",1,100))
  if(key=="applications")currentStages.set(stages)
  currentActor.set(actor)
  currentVisibility.set(visibility)
  if(order!=null)currentOrder.set(order)
  try{
   val result=super.execute(context)
   if(key!="applications")return result
   @Suppress("UNCHECKED_CAST")
   val value=result as Map<String,Any?>
   @Suppress("UNCHECKED_CAST")
   val rows=value["data"] as? List<Map<String,Any?>>?:emptyList()
   val decorated=value+("data" to InterviewInterests.decorate(rows,actor))
   context.setResult(modelId,datasetId,decorated)
   return decorated
  }finally{currentActor.remove();currentOrder.remove();currentVisibility.remove();currentStages.remove()}
 }
 override fun getRawConfig():Map<String,Any?> {
  val raw=super.getRawConfig()
  if(key!="applications"||currentActor.get()==null)return raw
  val groups=raw["conditionFormConfig"] as? List<*>?:return raw
  val rounds=ApplicationStateFilter.roundOptions(ConditionConfig(items=getConditions().items.filter{it.key==null}))
  return raw+("conditionFormConfig" to groups.map { original ->
   val group=RecruitmentDb.jsonMap(original)
   group+("formItems" to (group["formItems"] as? List<*>).orEmpty().map { originalField ->
    val field=RecruitmentDb.jsonMap(originalField)
    if(field["model"]!="state")field else field+("options" to ApplicationStateFilter.options(
     (field["options"] as? List<*>).orEmpty().map{RecruitmentDb.jsonMap(it)},rounds))
   })
  })
 }
 override fun getOrder():List<String>?=currentOrder.get()?:super.getOrder()
 override fun getConditions():ConditionConfig {
  val actor=currentActor.get()
  val access=com.zz.platform.sd.hr.security.HrAccess
  val scope=if(actor==null)listOf(ConditionItem(var_="t1.id",values=listOf(-1L)))else when(key){
   "notifications"->emptyList()
   "policies"->access.conditions("t1.job_id",actor)
   "appointments"->access.conditions("a.job_id",actor,setOf(access.RECRUITER))
   else->access.conditions(if(key=="applications")"t1.job_id"else"a.job_id",actor)
  }
  val visible=when(key){
   "applications"->OfflineReviewRules.applicationVisibility()
   "interviews","appointments","evaluations"->listOf(ConditionItem(var_="a.archived",values=listOf(false)))
   else->emptyList()
  }
  val evaluationVisibility=if(key=="evaluations"&&actor!=null)listOf(ConditionItem(var_="",items=listOf(ConditionItem(var_="t1.state",values=listOf("submitted")),ConditionItem(var_="t1.employee_id",values=listOf(actor.id),join="OR"))))else emptyList()
  val filters=super.getConditions()?.items.orEmpty().map {
   if(key=="applications"&&it.key=="state")ApplicationStateFilter.condition(it,currentStages.get().orEmpty())else it
  }
  return ConditionConfig(items=filters+listOf(ConditionItem(var_="t1.tenant_id",values=listOf(JobAccess.TENANT)),ConditionItem(var_="t1.application_id",values=listOf("hr")))+scope+visible+evaluationVisibility+currentVisibility.get().orEmpty())
 }

}
@Dataset(type=DatasetType.SQL,applicationId="hr",modelId="recruitment",datasetIds=["applications"]) @Component class ApplicationList:RecruitmentList("applications")
@Dataset(type=DatasetType.SQL,applicationId="hr",modelId="recruitment",datasetIds=["interviews"]) @Component class InterviewList:RecruitmentList("interviews")
@Dataset(type=DatasetType.SQL,applicationId="hr",modelId="recruitment",datasetIds=["appointments"])
@Component
class AppointmentList : RecruitmentList("appointments") {
 override fun getJoins(): JoinTableConfig? = super.getJoins()?.let { it.copy(cols = it.cols + reminderColumn) }

 // Keep list eligibility aligned with AppointmentReminder. Preview and send recheck recipients and permissions.
 private val reminderColumn = """
    case
      when t1.mode <> 'human' or a.state in ('hired','not_hired','withdrawn','closed','offer_accepted') then false
      when sp.id is not null then
        sp.state = 'awaiting_interviewer'
        and sp.expires_at > (current_timestamp at time zone 'UTC')
        and sp.source_revision = a.revision
        and sp.interviewer_id is not null
      when ap.id is null or (a.current_appointment_id is not null and a.current_appointment_id <> ap.id)
        or (a.current_round_no is not null and a.current_round_no <> ap.round_no) then false
      when ap.state = 'proposed' then
        ap.expires_at > (current_timestamp at time zone 'UTC') and exists (
          select 1 from hr_appointment_participant p
          where p.tenant_id = ap.tenant_id and p.application_id = ap.application_id and p.appointment_id = ap.id
            and p.kind = 'employee' and p.assignment_state = 'active' and p.confirmed = false
        )
      when (ap.state = 'completed' or ap.state = 'confirmed' and ap.end_at <= (current_timestamp at time zone 'UTC'))
        and coalesce(team.state, 'collecting') = 'collecting' and ir.id is null then exists (
          select 1 from hr_appointment_participant p
          where p.tenant_id = ap.tenant_id and p.application_id = ap.application_id and p.appointment_id = ap.id
            and p.kind = 'employee' and p.assignment_state = 'active'
            and (case when ap.evaluation_roster is null then p.confirmed else exists (
              select 1 from jsonb_array_elements(ap.evaluation_roster) member
              where member->>'employeeId' = p.participant_id::text
            ) end)
            and not exists (
              select 1 from hr_evaluation e
              where e.tenant_id = p.tenant_id and e.application_id = p.application_id
                and e.appointment_id = p.appointment_id and e.employee_id = p.participant_id and e.state = 'submitted'
            )
        )
      else false
    end as can_remind
 """.trimIndent().lineSequence().joinToString(" ") { it.trim() }
}
@Dataset(type=DatasetType.SQL,applicationId="hr",modelId="recruitment",datasetIds=["evaluations"]) @Component class EvaluationList:RecruitmentList("evaluations")
@Dataset(type=DatasetType.SQL,applicationId="hr",modelId="recruitment",datasetIds=["policies"]) @Component class PolicyList:RecruitmentList("policies")
@Dataset(type=DatasetType.SQL,applicationId="hr",modelId="recruitment",datasetIds=["notifications"]) @Component class NotificationList:RecruitmentList("notifications")
