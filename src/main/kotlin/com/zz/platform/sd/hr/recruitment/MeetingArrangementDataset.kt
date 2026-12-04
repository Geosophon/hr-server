package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.annotation.DatasetType
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess
import org.noear.solon.annotation.Component

@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="meetingArrangement",datasetIds=["recipients","history","resend","copyDetail"])
@Component
class MeetingArrangementDataset(private val schedules:SchedulingService,private val applications:ApplicationService,private val dispatch:MeetingDispatch) : BeanDataset() {
    private fun input(c:Context,key:String)=c.getParam("meetingArrangement",key).orEmpty()
    fun recipients(c:Context):Any {
        val p=input(c,"recipients");JobRules.rejectUnknown(p,setOf("id","keyword","page","pageSize","selectedIds"))
        schedules.row(JobRules.positiveId(p["id"]),RecruitmentAccess.admin(c))
        val keyword=RecruitmentRules.text(p,"keyword",100)
        val page=p["page"]?.toString()?.toIntOrNull()?.coerceIn(1,10000)?:1
        val size=p["pageSize"]?.toString()?.toIntOrNull()?.coerceIn(1,50)?:50
        val rows=RecruitmentDb.query(getSysDb(),"select distinct u.id as value,u.name as label from zz_user u join zz_tenant_application_user m on m.user_id=u.id where u.status=1 and u.id>0 and m.tenant_id=? and m.application_id=? and u.name ilike ? order by u.name,u.id limit $size offset ${(page-1)*size}",RecruitmentDb.scope+listOf("%$keyword%"))
        val selected=MeetingArrangementDispatchRules.ids(p["selectedIds"])
        val selectedRows=if(selected.isEmpty())emptyList()else RecruitmentDb.query(getSysDb(),"select distinct u.id as value,u.name as label from zz_user u join zz_tenant_application_user m on m.user_id=u.id where u.status=1 and u.id>0 and m.tenant_id=? and m.application_id=? and u.id in (${selected.joinToString{"?"}})",RecruitmentDb.scope+selected)
        return mapOf("data" to (selectedRows+rows).distinctBy{it["value"].toString()})
    }
    fun history(c:Context):Any=mapOf("data" to history(input(c,"history"),RecruitmentAccess.admin(c)))
    internal fun history(p:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(p,setOf("id","beforeId","pageSize"))
        val db=RecruitmentDb.db();val id=JobRules.positiveId(p["id"]);schedules.row(id,actor)
        MeetingArrangementDispatch.requireInstalled(db)
        val size=p["pageSize"]?.toString()?.toIntOrNull()?.coerceIn(1,50)?:20
        val before=p["beforeId"]?.let{JobRules.positiveId(it)}
        // Anyline parses LIMIT before binding; use the validated integer, never request SQL.
        val rows=RecruitmentDb.query(db,"select id,send_kind,founder_name,confirmed_at,snapshot::text as snapshot from hr_meeting_arrangement_send where tenant_id=? and application_id=? and appointment_id=?"+(if(before!=null)" and id<?"else"")+" order by id desc limit $size",RecruitmentDb.scope+id+listOfNotNull(before))
        val all=if(rows.isEmpty())emptyList()else RecruitmentDb.query(db,"select d.id,d.send_id,d.recipient_name,d.recipient_role,d.channel,coalesce(n.state,d.state) as state,coalesce(n.error_code,d.error_code) as error_code,coalesce(n.error_message,d.error_message) as error_message,coalesce(n.update_time,d.update_time) as update_time,d.calendar_sync_id as calendar_id,n.accepted_at from hr_meeting_arrangement_delivery d left join hr_notification_task n on n.id=d.notification_task_id and n.tenant_id=d.tenant_id and n.application_id=d.application_id where d.tenant_id=? and d.application_id=? and d.send_id in (${rows.joinToString{"?"}}) order by d.id",RecruitmentDb.scope+rows.map{JobRules.positiveId(it["id"])})
        val history=rows.map{it+mapOf("snapshot" to RecruitmentDb.jsonMap(it["snapshot"]),"deliveries" to all.filter{d->d["sendId"].toString()==it["id"].toString()})}
        val legacy=if(before==null)RecruitmentDb.query(db,"select id,event_type,recipient_kind,channel,state,error_code,error_message,found_time from hr_notification_task where tenant_id=? and application_id=? and appointment_id=? and event_type='meeting_ready' order by found_time desc,id desc limit 40",RecruitmentDb.scope+id)else emptyList()
        return mapOf("items" to history,"legacy" to legacy,"nextId" to if(rows.size==size)rows.last()["id"]else null)
    }
    fun resend(c:Context):Any {
        val actor=RecruitmentAccess.admin(c);val p=input(c,"resend")
        JobRules.rejectUnknown(p,setOf("id","expectedRevision","requestId","ccEmployeeIds","previewRevision"))
        return mapOf("data" to RecruitmentDb.tx{db->
            val a=schedules.row(JobRules.positiveId(p["id"]),actor,db,true)
            val auto=a["meetingProvider"] in setOf("wecom","livekit")
            if(c.zzUrl.buttonId!=(if(auto)"confirmMeetingSend"else"meeting"))JobRules.fail("请通过对应的会议发送权限操作",403)
            MeetingArrangementDispatch.replay(db,JobRules.positiveId(a["id"]),p)?.let{return@tx it}
            RecruitmentRules.checkRevision(a,p)
            val app=applications.managed(db,JobRules.positiveId(a["applicationRecordId"]),actor)
            val content=if(auto){
                val task=MeetingDispatch.approvedTask(db,a)?:JobRules.fail("请先预览并确认会议发送",409)
                if(task["revision"].toString()!=p["previewRevision"].toString()||!dispatch.authorized(db,a,task))JobRules.fail("会议预览已变化，请刷新预览",409)
                dispatch.build(db,a,task)
            }else null
            MeetingArrangementDispatch.enqueue(db,a,app,p,actor,content,true)
        })
    }
    fun copyDetail(c:Context):Any=mapOf("data" to copyDetail(input(c,"copyDetail"),HrAccess.actor(c)))
    internal fun copyDetail(p:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(p,setOf("sendId"))
        if(!HrAccess.member(actor))JobRules.fail("当前员工已失效",403)
        val db=RecruitmentDb.db();MeetingArrangementDispatch.requireInstalled(db);val id=JobRules.positiveId(p["sendId"])
        if(RecruitmentDb.query(db,"select id from hr_meeting_arrangement_delivery where tenant_id=? and application_id=? and send_id=? and recipient_id=? and recipient_role='cc' limit 1",RecruitmentDb.scope+listOf(id,actor.id)).isEmpty())JobRules.fail("本次安排未抄送给您",403)
        val send=MeetingArrangementDispatch.send(db,id);val snapshot=RecruitmentDb.jsonMap(send["snapshot"])
        val a=RecruitmentDb.row(db,"hr_appointment",JobRules.positiveId(send["appointmentId"]),"id,state,revision,end_at")
        val active=a["state"]=="confirmed"&&a["revision"].toString()==send["appointmentRevision"].toString()&&!MeetingDispatchRules.hasEnded(a)
        return snapshot.filterKeys{it in setOf("startAt","endAt","roundNo","meetingMode","meetingAddress","meetingUrl","candidateName","jobTitle","title")}.let{if(active&&snapshot["meetingProvider"]!="livekit")it else it.filterKeys{key->key!="meetingUrl"}}+mapOf("active" to active,"title" to MeetingArrangementDispatchRules.title(snapshot["title"]))
    }
}
