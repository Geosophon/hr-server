package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component
import com.zz.platform.sd.hr.ai.InternalAgents

@Component
class ApplicationService(private val ai:InternalAgents) {
    companion object {
        const val AI_STATE_COLUMNS="id,state,revision,(select r.conclusion from hr_interview_result r where r.id=hr_application.latest_interview_result_id and r.tenant_id=hr_application.tenant_id and r.application_id=hr_application.application_id) as latest_conclusion"
        const val APP_COLUMNS="id,candidate_id,job_id,job_version_id,resume_version_id,policy_id,state,current_round_no,current_appointment_id,current_offer_id,latest_interview_result_id,(select r.conclusion from hr_interview_result r where r.id=hr_application.latest_interview_result_id) as latest_conclusion,revision,archived,snapshot::text as snapshot,found_time,update_time"
    }
    fun owned(db:AnylineService<*>,id:Long,actor:RecruitmentDb.Actor,lock:Boolean=false):Map<String,Any?> {
        val row=RecruitmentDb.row(db,"hr_application",id,APP_COLUMNS,lock)
        if(row["archived"]==true)JobRules.fail("投递记录不存在",404)
        if(actor.type=="candidate" && row["candidateId"].toString()!=actor.id.toString())JobRules.fail("无权访问该申请",403)
        return row
    }
    fun managed(db:AnylineService<*>,id:Long,actor:RecruitmentDb.Actor,lock:Boolean=false):Map<String,Any?> {
        val row=owned(db,id,actor,lock)
        com.zz.platform.sd.hr.security.HrAccess.requireEmployee(actor)
        return row
    }
    fun event(db:AnylineService<*>,app:Map<String,Any?>,event:String,target:String,reason:String,actor:RecruitmentDb.Actor,payload:Map<String,Any?> = emptyMap()) {
        val round=payload["roundNo"]?:app["currentRoundNo"]
        val publicLabel=payload["publicLabel"]?:InterviewFlow.label(app+mapOf("state" to target,"currentRoundNo" to round))
        val eventPayload=payload+mapOf("roundNo" to round,"publicLabel" to publicLabel)
        RecruitmentDb.insert(db,"hr_application_event",mapOf("applicationRecordId" to JobRules.positiveId(app["id"]),"eventType" to event,"fromState" to app["state"],"toState" to target,"reason" to reason,"payload" to RecruitmentDb.encode(eventPayload)),actor)
        RecruitmentDb.execute(db,"update hr_application set state=?,revision=revision+1,updater=?,updater_name=?,update_time=?,actor_type=? where tenant_id=? and application_id=? and id=?",listOf(target,actor.id,actor.name,RecruitmentDb.now(),actor.type)+RecruitmentDb.scope+JobRules.positiveId(app["id"]))
    }
    fun profile(actor:RecruitmentDb.Actor):Map<String,Any?> {
        val row=RecruitmentDb.row(RecruitmentDb.db(),"hr_candidate",actor.id,"id,name,phone,contact_phone,contact_status,profile::text as profile,revision")
        return mapOf("id" to row["id"],"name" to row["name"],"phoneMasked" to row["phone"]?.toString()?.let{it.take(3)+"****"+it.takeLast(4)},"contactPhone" to row["contactPhone"],"contactStatus" to row["contactStatus"],"profile" to RecruitmentDb.jsonMap(row["profile"]),"revision" to row["revision"],"source" to "candidate_self_report")
    }
    fun saveProfile(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("profile","expectedRevision"));val data=RecruitmentRules.profile(input["profile"] as? Map<String,Any?>?:JobRules.fail("缺少个人资料",400))
        RecruitmentDb.tx{db->val old=RecruitmentDb.row(db,"hr_candidate",actor.id,"id,revision",true);RecruitmentRules.checkRevision(old,input);RecruitmentDb.update(db,"hr_candidate",actor.id,mapOf("name" to data["name"],"profile" to RecruitmentDb.encode(data),"revision" to old["revision"].toString().toInt()+1),actor)}
        return profile(actor)
    }
    fun resumes(actor:RecruitmentDb.Actor):List<Map<String,Any?>> {
        val parts=ResumeRecord.parts.values.joinToString(","){"r."+RecruitmentDb.snake(it)+"::text as "+RecruitmentDb.snake(it)}
        return RecruitmentDb.query("select r.id,r.version_no,r.profile::text as profile,r.resume_text,r.confirmed,r.found_time,a.id as asset_id,a.file_name,"+parts+" from hr_resume_version r join hr_asset a on a.id=r.asset_id and a.candidate_id=r.candidate_id where r.tenant_id=? and r.application_id=? and r.candidate_id=? order by r.version_no desc limit 50",RecruitmentDb.scope+actor.id).map{row->val data=ResumeRecord.fromRow(row);row+mapOf("profile" to RecruitmentDb.jsonMap(row["profile"]),"resumeData" to data,"resumeFields" to ResumeRecord.fields(data))}
    }

    fun saveResume(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("assetId","resumeText","confirmed","parseId","parseRevision","contactPhone","contactConfirmed","resumeData"));if(input["confirmed"]!=true)JobRules.fail("请确认简历和本人资料",400)
        val text=RecruitmentRules.text(input,"resumeText",60000)
        val contact=input["contactPhone"]?.let{RecruitmentRules.text(input,"contactPhone",40,true).replace(Regex("[ ()-]"),"")}
        if(contact!=null && (input["contactConfirmed"]!=true||!Regex("\\+?[1-9][0-9]{5,14}").matches(contact)))JobRules.fail("请填写有效联系电话并确认供招聘联系",400)
        return RecruitmentDb.tx{db->
            val candidate=RecruitmentDb.row(db,"hr_candidate",actor.id,"id,name,profile::text as profile,revision",true);RecruitmentRules.profile(RecruitmentDb.jsonMap(candidate["profile"]))
            val asset=RecruitmentDb.row(db,"hr_asset",JobRules.positiveId(input["assetId"]),"id,candidate_id,kind,status")
            if(asset["candidateId"].toString()!=actor.id.toString() || asset["kind"]!="resume" || asset["status"]!="validated")JobRules.fail("简历文件不属于本人或不可用",403)
            val parseId=input["parseId"]?.let{JobRules.positiveId(it)}
            var parsedOutput=emptyMap<String,Any?>()
            if(parseId!=null){
                val parsed=RecruitmentDb.row(db,"hr_resume_parse",parseId,"id,candidate_id,asset_id,state,revision,output::text as output",true)
                if(parsed["candidateId"].toString()!=actor.id.toString()||parsed["assetId"].toString()!=asset["id"].toString()||parsed["state"]!="needs_review"||parsed["revision"].toString()!=input["parseRevision"]?.toString())JobRules.fail("解析来源已变化，请重新核对资料",409)
                parsedOutput=RecruitmentDb.jsonMap(parsed["output"])
            }
            if(contact!=null){
                RecruitmentDb.update(db,"hr_candidate",actor.id,mapOf("contactPhone" to contact,"contactStatus" to "self_confirmed","contactConfirmedAt" to RecruitmentDb.now(),"revision" to candidate["revision"].toString().toInt()+1),actor)
                RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "candidate","entityId" to actor.id,"operation" to "confirm_contact","reason" to "本人确认招聘联系方式，未验证号码归属","metadata" to RecruitmentDb.encode(mapOf("assetId" to asset["id"],"parseId" to parseId))),actor)
            }
            val rawData=ResumeRecord.data(input["resumeData"],parsedOutput.ifEmpty{mapOf("profile" to RecruitmentDb.jsonMap(candidate["profile"]))})
            val resumeData=ResumeRecord.confirmed(rawData,parsedOutput,candidate["name"].toString(),contact?:ResumeRecord.fields(rawData)["phone"].toString())
            val confirmedText=if(input.containsKey("resumeData"))ResumeRecord.resumeText(resumeData)else text
            val version=RecruitmentDb.query(db,"select coalesce(max(version_no),0) as n from hr_resume_version where tenant_id=? and application_id=? and candidate_id=?",RecruitmentDb.scope+actor.id).first()["n"].toString().toInt()+1
            val id=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to actor.id,"assetId" to JobRules.positiveId(asset["id"]),"versionNo" to version,"profile" to candidate["profile"].toString(),"resumeText" to confirmedText,"confirmed" to true,"parseId" to parseId,"contactPhone" to contact)+ResumeRecord.storage(resumeData,input.containsKey("resumeData")),actor)
            mapOf("id" to id.toString(),"versionNo" to version,"source" to "candidate_confirmed","parseState" to "pending_ai_or_manual")
        }
    }
    fun confirmResume(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("assetId","parseId","parseRevision","name","phone","confirmed","resumeData"))
        if(actor.type!="candidate"||input["confirmed"]!=true)JobRules.fail("请确认姓名、电话及本人的简历",400)
        val name=RecruitmentRules.text(input,"name",80,true);val phone=RecruitmentRules.text(input,"phone",40,true).replace(Regex("[ ()-]"),"")
        if(!Regex("\\+?[1-9][0-9]{5,14}").matches(phone))JobRules.fail("请核对有效手机号",400)
        return RecruitmentDb.tx{db->
            val candidate=RecruitmentDb.row(db,"hr_candidate",actor.id,"id,status,profile::text as profile,revision",true)
            if(candidate["status"]!="active"||RecruitmentDb.query(db,"select id from hr_candidate_identity where tenant_id=? and application_id=? and candidate_id=? and provider in ('wechat_mp','phone_sms')",RecruitmentDb.scope+actor.id).isEmpty())JobRules.fail("当前身份尚未确认，请重新验证",403)
            val asset=RecruitmentDb.row(db,"hr_asset",JobRules.positiveId(input["assetId"]),"id,candidate_id,kind,status")
            if(asset["candidateId"].toString()!=actor.id.toString()||asset["kind"]!="resume"||asset["status"]!="validated")JobRules.fail("简历不属于当前登录身份",403)
            val pid=JobRules.positiveId(input["parseId"])
            val parsed=RecruitmentDb.row(db,"hr_resume_parse",pid,"id,candidate_id,asset_id,state,revision,output::text as output",true)
            if(parsed["candidateId"].toString()!=actor.id.toString()||parsed["assetId"].toString()!=asset["id"].toString()||parsed["revision"].toString()!=input["parseRevision"].toString())JobRules.fail("解析来源已变化，请重新核对",409)
            if(parsed["state"] !in setOf("needs_review","needs_manual","blocked","failed"))JobRules.fail("简历仍在解析或结果待核查，请稍后确认",409)
            val output=RecruitmentDb.jsonMap(parsed["output"])
            val resumeData=ResumeRecord.confirmed(input["resumeData"],output,name,phone)
            val existing=RecruitmentDb.query(db,"select id,profile::text as profile,contact_phone,"+ResumeRecord.selectColumns+" from hr_resume_version where tenant_id=? and application_id=? and candidate_id=? and parse_id=? order by version_no desc limit 1",RecruitmentDb.scope+listOf(actor.id,pid)).firstOrNull()
            if(existing!=null){if(RecruitmentDb.jsonMap(existing["profile"])["name"]!=name||existing["contactPhone"]!=phone||input.containsKey("resumeData")&&ResumeRecord.fromRow(existing)!=resumeData)JobRules.fail("此简历已确认，请上传新版本后修改",409);return@tx mapOf("id" to existing["id"],"duplicate" to true,"contactStatus" to "self_confirmed")}
            val text=if(input.containsKey("resumeData")||output.containsKey("baseInfo"))ResumeRecord.resumeText(resumeData)else output["resumeText"]?.toString()?:RecruitmentDb.jsonList(RecruitmentDb.encode(output["textBlocks"]?:emptyList<Any>())).joinToString("\n"){it["text"].toString()}
            if(text.length>60000)JobRules.fail("简历文字超出范围",400)
            val profile=ResumeRecord.profile(resumeData)
            RecruitmentDb.update(db,"hr_candidate",actor.id,mapOf("name" to name,"profile" to RecruitmentDb.encode(profile),"contactPhone" to phone,"contactStatus" to "self_confirmed","contactConfirmedAt" to RecruitmentDb.now(),"revision" to candidate["revision"].toString().toInt()+1),actor)
            val version=RecruitmentDb.query(db,"select coalesce(max(version_no),0) as n from hr_resume_version where tenant_id=? and application_id=? and candidate_id=?",RecruitmentDb.scope+actor.id).first()["n"].toString().toInt()+1
            val id=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to actor.id,"assetId" to JobRules.positiveId(asset["id"]),"versionNo" to version,"profile" to RecruitmentDb.encode(profile),"resumeText" to text,"confirmed" to true,"parseId" to pid,"contactPhone" to phone)+ResumeRecord.storage(resumeData,input.containsKey("resumeData")),actor)
            RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "candidate","entityId" to actor.id,"operation" to "confirm_resume_contact","reason" to "本人确认姓名与联系方式，未验证号码归属","metadata" to RecruitmentDb.encode(mapOf("assetId" to asset["id"],"parseId" to pid,"resumeVersionId" to id))),actor)
            mapOf("id" to id.toString(),"versionNo" to version,"contactStatus" to "self_confirmed","duplicate" to false)
        }
    }
    fun apply(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("jobId","resumeVersionId","idempotencyKey","confirmed","isReferral","referrerName"));if(input["confirmed"]!=true)JobRules.fail("请确认投递",400)
        val key=RecruitmentRules.text(input,"idempotencyKey",80,true);val jobId=JobRules.positiveId(input["jobId"])
        return RecruitmentDb.tx{db->
            val candidate=RecruitmentDb.row(db,"hr_candidate",actor.id,"id,contact_phone,contact_status",true)
            val previous=RecruitmentDb.query(db,"select id,job_id,resume_version_id from hr_application where tenant_id=? and application_id=? and candidate_id=? and idempotency_key=?",RecruitmentDb.scope+listOf(actor.id,key)).firstOrNull()
            if(previous!=null){if(previous["jobId"].toString()!=jobId.toString() || previous["resumeVersionId"].toString()!=input["resumeVersionId"].toString())JobRules.fail("重复请求与原投递不一致",409);return@tx mapOf("id" to previous["id"],"duplicate" to true)}
            val notice=RecruitmentDb.query(db,"select id from hr_recruitment_policy where tenant_id=? and application_id=? and kind='privacy' and status='published' order by version_no desc limit 1",RecruitmentDb.scope).firstOrNull()?:JobRules.fail("招聘告知尚未发布",503)
            if(RecruitmentDb.query(db,"select id from hr_consent where tenant_id=? and application_id=? and candidate_id=? and policy_id=? and purpose='recruitment' and accepted=true",RecruitmentDb.scope+listOf(actor.id,JobRules.positiveId(notice["id"]))).isEmpty())JobRules.fail("招聘告知已更新，请重新登录并确认最新版本",409)
            val resume=RecruitmentDb.row(db,"hr_resume_version",JobRules.positiveId(input["resumeVersionId"]),"id,candidate_id,profile::text as profile,resume_text,confirmed,asset_id,contact_phone,resume_reviewed,"+ResumeRecord.selectColumns)
            if(resume["candidateId"].toString()!=actor.id.toString() || resume["confirmed"]!=true)JobRules.fail("简历版本不属于本人或尚未确认",403)
            val upload=RecruitmentDb.jsonMap(RecruitmentDb.row(db,"hr_asset",JobRules.positiveId(resume["assetId"]),"upload_context::text as upload_context")["uploadContext"])
            if(upload["autoSave"]==true&&upload["savedParseRevision"]==null)JobRules.fail("简历正在后台解析，请稍后使用已保存的解析版本",409)
            if(RecruitmentDb.query(db,"select id from hr_candidate_identity where tenant_id=? and application_id=? and candidate_id=? and provider in ('wechat_mp','phone_sms')",RecruitmentDb.scope+actor.id).isNotEmpty()&&resume["contactPhone"]?.toString().isNullOrBlank())JobRules.fail("请先核对并确认简历手机号",400)
            val resumeContact=ApplicationDedup.phone(resume["contactPhone"])
            val contact=if(upload["autoSave"]==true&&resume["resumeReviewed"]!=true)ApplicationDedup.confirmedPhone(candidate)?.takeIf{it==resumeContact}else resumeContact
            ApplicationDedup.requireNew(db,JobRules.positiveId(resume["assetId"]),actor.id,contact)
            val job=RecruitmentDb.query(db,"select j.id,j.status,j.published_version_id,v.snapshot::text as snapshot from hr_job j join hr_job_version v on v.id=j.published_version_id and v.job_id=j.id where j.tenant_id=? and j.application_id=? and j.id=? for update of j",RecruitmentDb.scope+jobId).firstOrNull()?:JobRules.fail("职位暂未开放",404)
            if(job["status"]!="published")JobRules.fail("职位已停招，不能投递",409)
            if(RecruitmentDb.query(db,"select id from hr_application where tenant_id=? and application_id=? and candidate_id=? and job_id=? and state not in ('withdrawn','closed','hired','not_hired')",RecruitmentDb.scope+listOf(actor.id,jobId)).isNotEmpty())JobRules.fail("已投递该岗位，请查看已有申请",409)
            val policy=RecruitmentDb.query(db,"select id,snapshot::text as snapshot from hr_recruitment_policy where tenant_id=? and application_id=? and kind='job' and job_id=? and status='published' order by version_no desc limit 1",RecruitmentDb.scope+jobId).firstOrNull()
            val snapshot=ApplicationReferral.fields(input)+mapOf("sourceType" to ApplicationSource.WECHAT,"contactPhone" to contact,"contactConfirmed" to (contact!=null),"job" to RecruitmentDb.jsonMap(job["snapshot"]),"profile" to RecruitmentDb.jsonMap(resume["profile"]),"resumeText" to resume["resumeText"],"assetId" to resume["assetId"],"resumeData" to ResumeRecord.fromRow(resume),"resumeFields" to ResumeRecord.fields(ResumeRecord.fromRow(resume)),"policy" to policy?.let{RecruitmentDb.jsonMap(it["snapshot"])}.orEmpty())
            val id=RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to actor.id,"jobId" to jobId,"jobVersionId" to JobRules.positiveId(job["publishedVersionId"]),"resumeVersionId" to JobRules.positiveId(resume["id"]),"policyId" to policy?.get("id")?.toString()?.toLong(),"state" to "screening_pending","revision" to 1,"idempotencyKey" to key,"snapshot" to RecruitmentDb.encode(snapshot)),actor)
            ApplicationDedup.submitted(db,JobRules.positiveId(resume["assetId"]),id,actor)
            RecruitmentDb.insert(db,"hr_application_event",mapOf("applicationRecordId" to id,"eventType" to "submitted","toState" to "screening_pending","reason" to "","payload" to "{}"),actor)
            RecruitmentDb.insert(db,"hr_notification_task",mapOf("applicationRecordId" to id,"eventType" to "submitted","recipientKind" to "candidate","recipientId" to actor.id,"channel" to "in_app","state" to "pending","dedupeKey" to "submitted:$id","payload" to RecruitmentDb.encode(mapOf("title" to "投递已提交","text" to "已收到投递，请等待招聘处理")),"availableAt" to RecruitmentDb.now()),actor)
            mapOf("id" to id.toString(),"state" to "screening_pending","duplicate" to false)
        }
    }
    private val labels=com.zz.platform.sd.hr.offer.OfferRules.applicationLabels+mapOf("resume_pending" to "简历后台解析中","resume_manual" to "简历已收到，待招聘人员处理","screening_pending" to "待初筛","screening_manual" to "待复核","first_manual_pending" to "待人工初面排期","waiting_first" to "待初面预约","first_scheduled" to "初面已预约","first_active" to "初面进行中","first_evaluation" to "人工初面待评价","first_review" to "初面待复核","waiting_second" to "待二面安排","second_scheduled" to "二面已预约","second_evaluation" to "二面已完成","decision_pending" to "招聘结果处理中","hired" to "已录用","not_hired" to "本次申请已结束","withdrawn" to "已撤回","closed" to "申请已关闭")
    private fun candidateStage(row:Map<String,Any?>,screenState:Any?):String = if(CandidateProgress.message(row["state"])!=null)CandidateProgress.ENDED else if(row["state"]=="screening_manual")when(screenState){"pending","running","retry_wait"->"简历初筛中";"blocked","failed","unknown"->"初筛未完成，待复核";else->"待复核"}else InterviewFlow.label(row)?:labels[row["state"]]?:"招聘处理中"
    fun candidateList(actor:RecruitmentDb.Actor):List<Map<String,Any?>> {
        val rows=RecruitmentDb.query("select id,state,current_round_no,latest_interview_result_id,(select r.conclusion from hr_interview_result r where r.id=hr_application.latest_interview_result_id) as latest_conclusion,revision,snapshot::text as snapshot,found_time,update_time from hr_application where tenant_id=? and application_id=? and candidate_id=? and archived=false order by found_time desc limit 100",RecruitmentDb.scope+actor.id)
        val states=if(rows.isEmpty())emptyMap()else RecruitmentDb.query("select distinct on(application_record_id) application_record_id,state from hr_ai_execution where tenant_id=? and application_id=? and kind='screen' and application_record_id in (${rows.joinToString{"?"}}) order by application_record_id,found_time desc,id desc",RecruitmentDb.scope+rows.map{JobRules.positiveId(it["id"])}).associate{it["applicationRecordId"].toString() to it["state"]}
        val outcomes=if(rows.isEmpty())emptyMap()else RecruitmentDb.query("select distinct on(application_record_id) application_record_id,payload::text as payload from hr_application_event where tenant_id=? and application_id=? and to_state in ('closed','not_hired') and application_record_id in (${rows.joinToString{"?"}}) order by application_record_id,found_time desc,id desc",RecruitmentDb.scope+rows.map{JobRules.positiveId(it["id"])}).associate{event->val payload=RecruitmentDb.jsonMap(event["payload"]);event["applicationRecordId"].toString() to (payload["decision"]=="reject" || payload["conclusion"]=="reject")}
        return rows.map{row->val job=RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(row["snapshot"])["job"]);mapOf("id" to row["id"],"state" to row["state"],"stateLabel" to candidateStage(row,states[row["id"].toString()]),"candidateMessage" to CandidateProgress.message(row["state"],outcomes[row["id"].toString()] ?: (row["latestConclusion"]=="reject")),"revision" to row["revision"],"title" to job["title"],"location" to job["location"],"submittedAt" to row["foundTime"],"updatedAt" to row["updateTime"])}
    }
    fun candidateDetail(id:Long,actor:RecruitmentDb.Actor):Map<String,Any?> {
        val row=owned(RecruitmentDb.db(),id,actor);val snap=RecruitmentDb.jsonMap(row["snapshot"])
        val appointments=RecruitmentDb.query("select id,round_no,mode,start_at,end_at,state,revision,meeting_url,meeting_state,meeting_provider,meeting_mode,meeting_address,note from hr_appointment where tenant_id=? and application_id=? and application_record_id=? and (state='confirmed' or state='proposed' and expires_at>?) order by start_at",RecruitmentDb.scope+listOf(id,RecruitmentDb.now())).map{it.filterKeys{k->k!="note" && (k!="meetingUrl" || it["state"]=="confirmed" && it["meetingState"] in setOf("manual_ready","auto_ready"))}}
        val events=RecruitmentDb.query("select event_type,to_state,found_time,payload::text as payload from hr_application_event where tenant_id=? and application_id=? and application_record_id=? and event_type not in ('screen_score_adjusted','referral_updated') order by found_time,id",RecruitmentDb.scope+id).map{event->val audit=event["eventType"]=="human_screen";val payload=RecruitmentDb.jsonMap(event["payload"]);mapOf("label" to if(CandidateProgress.eventMessage(event,payload)!=null)CandidateProgress.ENDED else if(audit)"复核通过，等待初面安排"else if(event["eventType"]=="screen_requested")"开始简历初筛"else if(payload["publicLabel"]!=null)payload["publicLabel"]else labels[event["toState"]]?:"招聘进度更新","time" to event["foundTime"],"reason" to CandidateProgress.eventMessage(event,payload))}
        val latest=RecruitmentDb.query("select state from hr_ai_execution where tenant_id=? and application_id=? and application_record_id=? and kind='screen' order by found_time desc,id desc limit 1",RecruitmentDb.scope+id).firstOrNull()
        val outcome=events.lastOrNull{it["reason"]!=null}
        val message=CandidateProgress.message(row["state"],if(outcome!=null)outcome["reason"]==CandidateProgress.REJECTED else row["latestConclusion"]=="reject")
        return mapOf("id" to row["id"],"state" to row["state"],"stateLabel" to candidateStage(row,latest?.get("state")),"candidateMessage" to message,"updatedAt" to row["updateTime"],"rejectionReason" to message,"revision" to row["revision"],"job" to snap["job"],"appointments" to appointments,"interviewRecords" to InterviewFlow.records(RecruitmentDb.db(),id,true),"events" to events)
    }
    fun withdraw(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","reason"));val reason=RecruitmentRules.text(input,"reason",1000)
        return RecruitmentDb.tx{db->val row=owned(db,JobRules.positiveId(input["id"]),actor,true);RecruitmentRules.checkRevision(row,input);if(row["state"] in RecruitmentRules.terminal||row["state"]=="offer_accepted")JobRules.fail("申请已结束或已接受 Offer，请联系招聘人员取消录用",409)
            val appId=JobRules.positiveId(row["id"]);com.zz.platform.sd.hr.offer.OfferLifecycle.cancel(db,appId,reason,actor);event(db,row,"withdrawn","withdrawn",reason,actor)
            RecruitmentDb.updateWhere(db,"hr_schedule_proposal",mapOf("state" to "cancelled"),"application_record_id=? and state in ('awaiting_interviewer','awaiting_candidate')",listOf(appId),actor,true)
            RecruitmentDb.updateWhere(db,"hr_interview",mapOf("state" to "cancelled","leaseHash" to null,"leaseUntil" to null),"application_record_id=? and state in ('await_provider','ready','active','finish_requested','technical_interrupted')",listOf(appId),actor,true)
            RecruitmentDb.updateWhere(db,"hr_appointment",mapOf("state" to "cancelled"),"application_record_id=? and state in ('proposed','confirmed')",listOf(appId),actor,true)
            CalendarSync.applicationChanged(db,appId,actor)
            RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "cancelled","leaseUntil" to null),"application_record_id=? and state in ('pending','blocked','running','retry_wait')",listOf(appId),actor)
            RecruitmentDb.updateWhere(db,"hr_ai_execution",mapOf("state" to "cancelled","leaseUntil" to null),"application_record_id=? and state in ('pending','running','blocked','retry_wait')",listOf(appId),actor)
            mapOf("ok" to true)
        }
    }
}
