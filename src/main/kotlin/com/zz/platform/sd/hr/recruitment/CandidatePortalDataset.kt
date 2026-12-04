package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.annotation.DatasetType
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.annotation.Component

@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="candidatePortal",datasetIds=["offerDocumentExport","offerDocumentStatus","offerDetail","offerRespond","offerDownload","claimOffline","confirmResume","timeOptions","chooseTime","parseResume","resumeParse","profile","saveProfile","resumes","saveResume","prepareUpload","download","applications","apply","detail","withdraw","available","pick","confirm","decline","notices","privacyHistory","privacyRequest","markNoticeRead"])
@Component
class CandidatePortalDataset(private val documents:com.zz.platform.sd.hr.offer.OfferDocumentJobs,private val applications:ApplicationService,private val offers:com.zz.platform.sd.hr.offer.OfferService,private val assets:AssetService,private val schedules:SchedulingService,private val privacy:PrivacyService,private val parsing:ResumeParsingService,private val proposals:com.zz.platform.sd.hr.interviewer.ProposalService,private val offline:OfflineResumeService):BeanDataset(){
    private fun input(context:Context,id:String):Map<String,Any?> {
        RecruitmentAccess.candidate(context)
        if(context.zzUrl.menuId!="candidatePortal")JobRules.fail("候选人入口无效",403)
        JobRules.rejectUnknown(context.param,setOf("candidatePortal.$id"));return context.getParam("candidatePortal",id).orEmpty()
    }
    private fun actor(context:Context)=RecruitmentAccess.candidate(context)
    private fun offerInput(c:Context,id:String):Map<String,Any?> {if(id=="offerRespond"&&!org.noear.solon.Solon.cfg().getBool("hr.offer.enabled",true))JobRules.fail("Offer 流程暂时维护中",503);return input(c,id)}
    fun offerDocumentExport(c:Context):Any=mapOf("data" to documents.create(input(c,"offerDocumentExport"),actor(c),true))
    fun offerDocumentStatus(c:Context):Any=mapOf("data" to documents.status(input(c,"offerDocumentStatus"),actor(c)))
    fun offerDetail(c:Context):Any=mapOf("data" to offers.detail(offerInput(c,"offerDetail"),actor(c),true))
    fun offerRespond(c:Context):Any=mapOf("data" to offers.respond(offerInput(c,"offerRespond"),actor(c)))
    fun offerDownload(c:Context):Any=mapOf("data" to offers.download(offerInput(c,"offerDownload"),actor(c),true))
    fun claimOffline(context:Context):Any=mapOf("data" to offline.claim(input(context,"claimOffline"),actor(context)))
    fun profile(context:Context):Any{input(context,"profile");return mapOf("data" to applications.profile(actor(context)))}
    fun saveProfile(context:Context):Any=mapOf("data" to applications.saveProfile(input(context,"saveProfile"),actor(context)))
    fun resumes(context:Context):Any{val p=input(context,"resumes");JobRules.rejectUnknown(p,setOf("includeUploads","assetId"));if(p["includeUploads"]!=null&&p["includeUploads"] !is Boolean)JobRules.fail("简历查询参数无效",400);if(p["includeUploads"]!=true&&p.containsKey("assetId"))JobRules.fail("简历查询参数无效",400);return mapOf("data" to if(p["includeUploads"]==true)parsing.uploads(actor(context),p["assetId"]?.let{JobRules.positiveId(it)})else applications.resumes(actor(context)))}
    fun confirmResume(context:Context):Any=mapOf("data" to applications.confirmResume(input(context,"confirmResume"),actor(context)))
    fun saveResume(context:Context):Any=mapOf("data" to applications.saveResume(input(context,"saveResume"),actor(context)))
    fun prepareUpload(context:Context):Any=mapOf("data" to assets.uploadTicket(input(context,"prepareUpload"),actor(context)))
    fun timeOptions(context:Context):Any{val p=input(context,"timeOptions");JobRules.rejectUnknown(p,setOf("applicationId"));return mapOf("data" to proposals.candidateOptions(JobRules.positiveId(p["applicationId"]),actor(context)))}
    fun chooseTime(context:Context):Any=mapOf("data" to proposals.choose(input(context,"chooseTime"),actor(context)))
    fun parseResume(context:Context):Any=mapOf("data" to parsing.enqueue(input(context,"parseResume"),actor(context)))
    fun resumeParse(context:Context):Any{val p=input(context,"resumeParse");JobRules.rejectUnknown(p,setOf("id"));return mapOf("data" to parsing.detail(JobRules.positiveId(p["id"]),actor(context)))}
    fun download(context:Context):Any{val p=input(context,"download");JobRules.rejectUnknown(p,setOf("assetId"));return mapOf("data" to assets.downloadTicket(JobRules.positiveId(p["assetId"]),actor(context)))}
    fun applications(context:Context):Any{input(context,"applications");return mapOf("data" to applications.candidateList(actor(context)))}
    fun apply(context:Context):Any=mapOf("data" to applications.apply(input(context,"apply"),actor(context)))
    fun detail(context:Context):Any{val p=input(context,"detail");JobRules.rejectUnknown(p,setOf("id"));return mapOf("data" to applications.candidateDetail(JobRules.positiveId(p["id"]),actor(context)))}
    fun withdraw(context:Context):Any=applications.withdraw(input(context,"withdraw"),actor(context))
    fun available(context:Context):Any{val p=input(context,"available");JobRules.rejectUnknown(p,setOf("applicationId"));return mapOf("data" to schedules.available(JobRules.positiveId(p["applicationId"]),actor(context)))}
    fun pick(context:Context):Any=mapOf("data" to schedules.pick(input(context,"pick"),actor(context)))
    fun confirm(context:Context):Any=schedules.confirm(input(context,"confirm"),actor(context))
    fun decline(context:Context):Any=schedules.cancel(input(context,"decline"),actor(context))
    fun privacyHistory(context:Context):Any{input(context,"privacyHistory");return mapOf("data" to privacy.candidateHistory(actor(context)))}
    fun privacyRequest(context:Context):Any=mapOf("data" to privacy.request(input(context,"privacyRequest"),actor(context)))
    fun markNoticeRead(context:Context):Any{val p=input(context,"markNoticeRead");JobRules.rejectUnknown(p,setOf("id"));val a=actor(context)
        return mapOf("data" to RecruitmentDb.tx{db->val notice=RecruitmentDb.row(db,"hr_notification_task",JobRules.positiveId(p["id"]),"id,recipient_kind,recipient_id,channel,state,read_at",true)
            if(notice["recipientKind"]!="candidate" || notice["recipientId"].toString()!=a.id.toString() || notice["channel"]!="in_app" || notice["state"]!="succeeded")JobRules.fail("无权读取该通知",403)
            if(notice["readAt"]==null)RecruitmentDb.update(db,"hr_notification_task",JobRules.positiveId(notice["id"]),mapOf("readAt" to RecruitmentDb.now()),a);mapOf("ok" to true)})}
    fun notices(context:Context):Any{
        input(context,"notices");val a=actor(context)
        return mapOf("data" to RecruitmentDb.query("select id,application_record_id,event_type,payload::text as payload,available_at,read_at from hr_notification_task where tenant_id=? and application_id=? and recipient_kind='candidate' and recipient_id=? and channel='in_app' and state='succeeded' order by available_at desc limit 50",RecruitmentDb.scope+a.id).map{
            val payload=RecruitmentDb.jsonMap(it["payload"])
            val description=when(val text=CandidateProgress.notice(it["eventType"],payload["noticeDescription"]?:payload["text"])) {
                "请登录招聘系统查看并确认最新安排"->"请查看最新面试安排，并按页面提示确认。"
                "请登录招聘系统查看最新安排"->"请查看最新招聘安排。"
                else->text
            }
            mapOf("id" to it["id"],"applicationId" to it["applicationRecordId"],"read" to (it["readAt"]!=null),"title" to payload["title"],"text" to NotificationContent.text(payload,description),"time" to it["availableAt"])
        })
    }
}
