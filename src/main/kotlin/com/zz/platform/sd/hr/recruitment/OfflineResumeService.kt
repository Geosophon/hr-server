package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.offer.OfferLifecycle
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component
import java.security.SecureRandom

object ClaimRules {
    fun phone(value:Any?):String {
        val phone=value?.toString()?.trim()?.replace(Regex("[ ()-]"),"").orEmpty()
        if(!Regex("\\+?[1-9][0-9]{5,14}").matches(phone))JobRules.fail("请填写有效招聘联系电话",400)
        return phone
    }
    fun code(value:Any?):String {
        val code=value?.toString()?.trim()?.uppercase()?.replace("-","").orEmpty()
        if(!Regex("(?:[0-9]{6}|[23456789ABCDEFGHJKLMNPQRSTUVWXYZ]{16})").matches(code))JobRules.fail("手机号或绑定码无效、已使用或已过期",400)
        return code
    }
    private val random=SecureRandom()
    fun freshCode():String = random.nextInt(1_000_000).toString().padStart(6,'0')
    fun unusedCode(generate:()->String = ::freshCode,available:(String)->Boolean):String {
        repeat(20){val code=generate();if(available(code))return code}
        JobRules.fail("绑定码生成繁忙，请稍后重试",409)
    }
}

@Component
class OfflineResumeService(private val auth:CandidateAuth,private val assets:AssetService,private val parsing:ResumeParsingService,private val applications:ApplicationService,private val merges:OfflineMergeApplications,private val maintenance:OfflineResumeMaintenance,private val splitting:OfflineResumeSplit) {
    private val columns="id,candidate_id,job_id,application_record_id,asset_id,parse_id,recommend_jobs,source,import_key,file_name,state,archived,revision,claim_phone,expires_at,claimed_at,claimed_by,founder,founder_name,found_time"
    private val screeningColumns="app.state as application_state,app.archived as application_archived,app.revision as application_revision,app.snapshot->>'offlineReviewPending'='true' as withdrawn_for_review,${OfflineReviewRules.arrangedSql()} as interview_arranged,exists(select 1 from hr_offer o where o.tenant_id=app.tenant_id and o.application_id=app.application_id and o.application_record_id=app.id and o.state='accepted') as accepted_offer,(select e.payload->>'decision' from hr_application_event e where e.tenant_id=app.tenant_id and e.application_id=app.application_id and e.application_record_id=app.id and e.event_type='human_screen' order by e.found_time desc,e.id desc limit 1)='pass' as screening_passed"
    private fun screening(db:AnylineService<*>,id:Long,lock:Boolean=false):Map<String,Any?> =
        RecruitmentDb.query(db,"select $screeningColumns from hr_application app where app.tenant_id=? and app.application_id=? and app.id=?"+(if(lock)" for update of app"else ""),RecruitmentDb.scope+id).firstOrNull().orEmpty()
    private fun row(id:Long,actor:RecruitmentDb.Actor,db:AnylineService<*> = RecruitmentDb.db(),lock:Boolean=false):Map<String,Any?> {
        val row=RecruitmentDb.row(db,"hr_offline_resume",id,columns,lock)
        if(row["archived"]==true)JobRules.fail("收录记录不存在",404)
        OfflineIntakeAccess.require(row,actor,db)
        return row+("candidateId" to (row["claimedBy"]?:row["candidateId"]))
    }
    fun list(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("page","pageSize","state","processingState","keyword","ids","fileType"))
        val page=JobRules.integer(input["page"]?:1,"页码",1,10000);val size=JobRules.integer(input["pageSize"]?:20,"每页条数",1,100)
        HrAccess.requireEmployee(actor)
        val ids=HrAccess.jobIds(actor,setOf(HrAccess.RECRUITER));val values=RecruitmentDb.scope.toMutableList<Any?>()
        val conditions=StringBuilder(" where r.tenant_id=? and r.application_id=? and r.archived=false and r.state<>'awaiting_file'")
        input["ids"]?.let{raw->
            val selected=raw as? List<*>?:JobRules.fail("本次收录编号格式无效")
            if(selected.isEmpty()||selected.size>30)JobRules.fail("本次收录编号数量无效")
            val recordIds=selected.map{JobRules.positiveId(it)}.distinct()
            conditions.append(" and r.id in (${recordIds.joinToString{"?"}})");values.addAll(recordIds)
        }
        if(ids!=null){conditions.append(" and (r.job_id in (${ids.ifEmpty{listOf(-1L)}.joinToString{"?"}}) or r.job_id is null and r.founder=?)");values.addAll(ids.ifEmpty{listOf(-1L)});values.add(actor.id)}
        val keyword=RecruitmentRules.text(input,"keyword",120)
        if(keyword.isNotBlank()){conditions.append(" and (position(? in lower(c.name))>0 or position(? in lower(j.title))>0 or position(? in lower(coalesce(a.file_name,r.file_name)))>0 or position(? in lower(a.upload_context->>'intakeName'))>0)");values.addAll(listOf(keyword.lowercase(),keyword.lowercase(),keyword.lowercase(),keyword.lowercase()))}
        val fileType=RecruitmentRules.text(input,"fileType",20)
        val filePattern=when(fileType){
            ""->null
            "pdf"->"\\.pdf$"
            "word"->"\\.(doc|docx)$"
            "image"->"\\.(png|jpe?g)$"
            else->JobRules.fail("文件类型无效",400)
        }
        if(filePattern!=null){conditions.append(" and lower(coalesce(a.file_name,r.file_name)) ~ ?");values.add(filePattern)}
        val state=RecruitmentRules.text(input,"state",30)
        if(state.isNotBlank()){if(state !in setOf("awaiting_file","awaiting_review","ready","claimed","closed"))JobRules.fail("收录状态无效",400);conditions.append(" and r.state=?");values.add(state)}
        val processing=RecruitmentRules.text(input,"processingState",30)
        when(processing){
            ""->Unit
            "uploaded"->conditions.append(" and r.state='awaiting_review' and p.id is null")
            "recommending"->conditions.append(" and r.state='awaiting_review' and p.state='running' and p.parse_trace->>'phase'='recommending'")
            "pending","running","needs_review","blocked","failed","needs_manual","unknown","cancelled"->{conditions.append(" and r.state='awaiting_review' and p.state=?");values.add(processing);if(processing=="running")conditions.append(" and coalesce(p.parse_trace->>'phase','')<>'recommending'")}
            "ready","claimed","closed"->{conditions.append(" and r.state=?");values.add(processing)}
            else->JobRules.fail("收录处理状态无效",400)
        }
        val from=" from hr_offline_resume r join hr_candidate c on c.id=r.candidate_id left join hr_job j on j.id=r.job_id left join hr_asset a on a.id=r.asset_id and a.tenant_id=r.tenant_id and a.application_id=r.application_id left join hr_resume_parse p on p.id=r.parse_id and p.tenant_id=r.tenant_id and p.application_id=r.application_id left join hr_application app on app.id=r.application_record_id and app.tenant_id=r.tenant_id and app.application_id=r.application_id left join hr_resume_version v on v.id=app.resume_version_id and v.tenant_id=r.tenant_id and v.application_id=r.application_id"
        val count=RecruitmentDb.query("select count(*) as n"+from+conditions,values).first()["n"]
        val factColumns=listOf("gender" to "gender","resume_phone" to "phone","education_level" to "education","school" to "school","major" to "major","work_experience" to "experience","target_job" to "target_job","intended_location" to "location","salary_min" to "salary_min","salary_max" to "salary_max").joinToString{(column,alias)->"case when r.state in ('ready','claimed') and v.resume_reviewed then v.$column else p.$column end as $alias"}
        // Anyline parses LIMIT/OFFSET before binding; both values are validated integers above.
        val data=RecruitmentDb.query("select r.id,r.job_id,coalesce(j.title,'不确定') as title,case when r.state in ('ready','claimed') and v.resume_reviewed then v.resume_name when r.state='awaiting_review' and jsonb_exists(a.upload_context,'splitSourceOfflineId') then coalesce(nullif(p.resume_name,''),'待核对线下简历') else coalesce(nullif(c.name,'待核对线下简历'),nullif(p.resume_name,''),'待核对线下简历') end as name,r.source,r.state,r.revision,r.application_record_id,r.asset_id,r.parse_id,r.expires_at,r.claimed_at,r.founder,r.founder_name,r.found_time,coalesce(nullif(a.upload_context->>'intakeName',''),nullif(r.file_name,''),a.file_name) as intake_name,coalesce(a.file_name,r.file_name) as file_name,p.state as parse_state,p.error_code as parse_error_code,p.parse_trace->>'phase' as parse_phase,p.revision as parse_revision,"+factColumns+","+screeningColumns+from+conditions+" order by r.found_time desc,r.id desc limit $size offset ${(page-1)*size}",values).map{it+OfflineIntakeState.fields(it)}
        return mapOf("data" to data,"pageInfo" to mapOf("page" to page,"pageSize" to size,"count" to count))
    }
    fun detail(id:Long,actor:RecruitmentDb.Actor):Map<String,Any?> {
        val record=row(id,actor)
        val jobTitle=record["jobId"]?.let{RecruitmentDb.query("select title from hr_job where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+JobRules.positiveId(it)).firstOrNull()?.get("title")}?:"不确定"
        val candidate=RecruitmentDb.row(RecruitmentDb.db(),"hr_candidate",JobRules.positiveId(record["candidateId"]),"id,name,contact_phone")
        val appSnapshot=record["applicationRecordId"]?.let{RecruitmentDb.jsonMap(RecruitmentDb.row(RecruitmentDb.db(),"hr_application",JobRules.positiveId(it),"snapshot::text as snapshot")["snapshot"])}.orEmpty()
        val fileName=record["assetId"]?.let{RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",JobRules.positiveId(it),"id,file_name")["fileName"]}?:record["fileName"]
        val imageContext=record["assetId"]?.let{RecruitmentDb.jsonMap(RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",JobRules.positiveId(it),"upload_context::text as upload_context")["uploadContext"])}.orEmpty()
        val splitPending=record["state"]=="awaiting_review"&&imageContext["splitSourceOfflineId"]!=null
        val pages=if(imageContext["imageGroup"]==true)assets.offlinePages(RecruitmentDb.db(),id,JobRules.positiveId(record["candidateId"]),imageContext["imageGroupId"]?.toString())else emptyList()
        val parse=record["parseId"]?.let{parsing.detail(JobRules.positiveId(it),actor)}
        val confirmed=appSnapshot.takeIf{record["state"] in setOf("ready","claimed")||it["offlineReviewPending"]==true&&it["offlineReviewParseId"]?.toString()==record["parseId"]?.toString()&&it["offlineReviewParseRevision"]?.toString()==parse?.get("revision")?.toString()}.orEmpty()
        val hashes=if(pages.isNotEmpty())pages.map{it["sha256"].toString()}else record["assetId"]?.let{listOf(RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",JobRules.positiveId(it),"sha256")["sha256"].toString())}.orEmpty()
        val facts=record["applicationRecordId"]?.let{screening(RecruitmentDb.db(),JobRules.positiveId(it))}.orEmpty()
        return record+facts+merges.metadata(RecruitmentDb.db(),record,actor)+mapOf("resumeSplit" to (if(fileName.toString().endsWith(".pdf",true)||pages.size>1)splitting.metadata(record)else null),"pageOrder" to maintenance.orderMetadata(RecruitmentDb.db(),id,actor),"jobTitle" to jobTitle,"resumeChecksum" to hashes.takeIf{it.isNotEmpty()&&record["state"]!="awaiting_file"}?.let{ResumeChecksums.document(it)},"name" to (if(splitPending)"待核对线下简历"else candidate["name"]),"phone" to (if(splitPending)null else candidate["contactPhone"]),"intakeName" to (imageContext["intakeName"]?.toString()?.takeIf{it.isNotBlank()}?:record["fileName"]?.toString()?.takeIf{it.isNotBlank()}?:fileName),"fileName" to fileName,"pages" to pages.map{mapOf("assetId" to it["id"],"fileName" to it["fileName"],"sha256" to it["sha256"],"pageIndex" to RecruitmentDb.jsonMap(it["uploadContext"])["pageIndex"])},"resumeData" to confirmed["resumeData"],"resumeFields" to confirmed["resumeFields"],"parse" to parse,"jobRecommendation" to parse?.let{RecruitmentDb.jsonMap(it["result"])["jobRecommendation"]})+OfflineIntakeState.fields(record+facts,parse.orEmpty())
    }
    fun progress(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","parseId","parseRevision"))
        val record=row(JobRules.positiveId(input["id"]),actor)
        val parseId=JobRules.positiveId(input["parseId"])
        if(record["parseId"]?.toString()!=parseId.toString())JobRules.fail("解析记录已变化，请重新展开",409)
        val result=parsing.progress(parseId,actor)
        if(result["revision"]?.toString()!=input["parseRevision"]?.toString())JobRules.fail("解析结果已更新，请刷新详情后重新展开",409)
        return result+("statusText" to OfflineIntakeState.fields(record,result)["processingLabel"])
    }
    fun prepare(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("jobId","source","importKey","fileName","size","files","sha256","intakeName","recommendJobs","recommendJobIds"))
        val pages=input["files"]?.let{ResumeImageGroups.files(it)}
        val hashes=pages?.map{it.sha256}?:input["sha256"]?.let{listOf(ResumeChecksums.hash(it))}
        if(!input.containsKey("jobId"))JobRules.fail("请选择职位或不确定",400)
        val jobId=OfflineIntakeAccess.job(input["jobId"])
        HrAccess.requireEmployee(actor)
        if(input.containsKey("recommendJobs")&&input["recommendJobs"] !is Boolean)JobRules.fail("推荐合适职位选项无效",400)
        val recommend=input["recommendJobs"]==true
        if(recommend&&jobId!=null)JobRules.fail("只有职位不确定时才可推荐合适职位",400)
        val recommendJobIds=OfflineRecommendationScope.validate(input["recommendJobIds"],recommend,actor)
        val source=RecruitmentRules.text(input,"source",200,true);val key=RecruitmentRules.text(input,"importKey",100,true)
        val fileName=pages?.first()?.fileName?:RecruitmentRules.filename(RecruitmentRules.text(input,"fileName",180,true))
        val intakeName=RecruitmentRules.text(input,"intakeName",180).ifBlank{fileName}
        val id=RecruitmentDb.tx{db->
            RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("offline-import:$key"))
            val existing=RecruitmentDb.query(db,"select id,job_id,source,state,recommend_jobs,founder from hr_offline_resume where tenant_id=? and application_id=? and import_key=?",RecruitmentDb.scope+key).firstOrNull()
            if(existing!=null&& (existing["jobId"].toString()!=jobId.toString()||existing["source"]!=source||existing["recommendJobs"]!=recommend))JobRules.fail("重试请求与原收录不一致",409)
            if(hashes!=null&&(existing==null||existing["state"]=="awaiting_file")){ResumeChecksums.lock(db,hashes);if(ResumeChecksums.exists(db,hashes,existing?.let{JobRules.positiveId(it["id"])}))return@tx 0L}
            if(existing!=null){OfflineIntakeAccess.require(existing,actor,db);return@tx JobRules.positiveId(existing["id"])}
            if(jobId!=null){val job=RecruitmentDb.query(db,"select id,status from hr_job where tenant_id=? and application_id=? and id=? for update",RecruitmentDb.scope+jobId).firstOrNull()?:JobRules.fail("职位不存在",404)
            if(job["status"]!="published")JobRules.fail("请选择正在招聘的职位",409)}
            val candidate=RecruitmentDb.insert(db,"hr_candidate",mapOf("phone" to null,"name" to "待核对线下简历","profile" to "{}","revision" to 1,"status" to "offline"),actor)
            RecruitmentDb.insert(db,"hr_offline_resume",mapOf("candidateId" to candidate,"jobId" to jobId,"recommendJobs" to recommend,"source" to source,"importKey" to key,"fileName" to fileName,"state" to "awaiting_file","revision" to 1),actor)
        }
        if(id==0L)return mapOf("duplicateContent" to true,"message" to ResumeChecksums.duplicateMessage)
        val record=row(id,actor)
        if(pages!=null)return RecruitmentDb.tx{db->
            val current=row(id,actor,db,true)
            mapOf("id" to current["id"],"pages" to assets.offlinePageTickets(db,current,pages,actor,intakeName,recommendJobIds))}
        if(assets.offlinePages(RecruitmentDb.db(),id,JobRules.positiveId(record["candidateId"])).isNotEmpty())JobRules.fail("此收录为多页图片，请保留原分组重试",409)
        if(record["assetId"]!=null){OfflineRecommendationScope.checkRetry(RecruitmentDb.jsonMap(RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",JobRules.positiveId(record["assetId"]),"upload_context::text as upload_context")["uploadContext"]),recommendJobIds);if(hashes!=null&&RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",JobRules.positiveId(record["assetId"]),"sha256")["sha256"]!=hashes.single())JobRules.fail("收录重试的文件内容已变化，请新建收录",409);return mapOf("id" to record["id"],"assetId" to record["assetId"],"duplicate" to true)}
        return mapOf("id" to record["id"],"permit" to assets.offlineUploadTicket(id,JobRules.positiveId(record["candidateId"]),input.filterKeys{it in setOf("fileName","size","sha256")}+mapOf("intakeName" to intakeName,"recommendJobIds" to recommendJobIds),actor),"duplicate" to false)
    }
    fun parse(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","parseId","parseRevision","resolution","confirmed","forcePdfImages"));val id=JobRules.positiveId(input["id"])
        if(input.containsKey("forcePdfImages")&&input["forcePdfImages"] !is Boolean)JobRules.fail("转图片解析选项无效",400)
        val forcePdfImages=input["forcePdfImages"]==true
        val resolution=RecruitmentRules.text(input,"resolution",10)
        if(input.containsKey("resolution")&&resolution !in setOf("retry","manual")||input.containsKey("confirmed")&&resolution.isBlank())JobRules.fail("解析处理方式无效",400)
        val parseId=RecruitmentDb.tx{db->
            val record=row(id,actor,db,true)
            if(record["state"]!="awaiting_review")JobRules.fail("当前收录已确认或关闭，不可重新解析",409)
            val retry=input.containsKey("parseId")
            if(retry){
                RecruitmentRules.checkRevision(record,input)
                if(record["parseId"]?.toString()!=input["parseId"]?.toString())JobRules.fail("解析记录已变化，请刷新后重试",409)
            }else if(input.containsKey("expectedRevision")||input.containsKey("parseRevision"))JobRules.fail("重新解析须提供原解析编号和修订号",400)
            if(resolution.isNotBlank()){
                if(!retry)JobRules.fail("请提供原解析记录及修订号",400)
                val previous=RecruitmentDb.row(db,"hr_resume_parse",JobRules.positiveId(input["parseId"]),"id,asset_id,candidate_id,state,revision,attempts,error_code",true)
                if(previous["assetId"].toString()!=record["assetId"].toString()||previous["candidateId"].toString()!=record["candidateId"].toString())JobRules.fail("解析记录不属于本次收录",409)
                val active=RecruitmentDb.query(db,"select t.id from hr_agent_task t join hr_agent_step_execution s on s.id=t.call_id and s.tenant_id=t.tenant_id and s.application_id=t.application_id where s.tenant_id=? and s.application_id=? and s.source_type='candidate_resume' and s.source_id=? and s.source_revision=? and t.state in ('queued','running') for update of t",RecruitmentDb.scope+listOf(JobRules.positiveId(previous["id"]),previous["revision"])).isNotEmpty()
                OfflineParseRecovery.validate(previous,input,active)
                val manual=resolution=="manual"
                val nextRevision=previous["revision"].toString().toInt()+1
                val reason=if(manual)"HR选择转人工核对中断的简历解析"else"HR确认重新解析中断任务，可能产生新的模型用量"
                RecruitmentDb.update(db,"hr_resume_parse",JobRules.positiveId(previous["id"]),mapOf("state" to "needs_manual","leaseUntil" to null,"errorCode" to "HR_RESOLVED_UNKNOWN","parseTrace" to RecruitmentDb.encode(mapOf("revision" to nextRevision,"attempt" to previous["attempts"],"phase" to "incomplete","state" to "needs_manual","message" to "HR已选择人工核对，请对照原简历补充资料")))+(if(manual)mapOf("revision" to nextRevision)else emptyMap()),actor)
                RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "offline_resume","entityId" to id,"operation" to "resolve_parse_unknown","reason" to reason,"metadata" to RecruitmentDb.encode(mapOf("parseId" to previous["id"],"parseRevision" to previous["revision"],"errorCode" to previous["errorCode"],"resolution" to resolution,"nextRevision" to nextRevision))),actor)
            }
            val parsed=if(resolution=="manual")JobRules.positiveId(input["parseId"])else parsing.enqueueTask(db,mapOf("assetId" to record["assetId"])+(if(retry)mapOf("id" to input["parseId"],"expectedRevision" to input["parseRevision"])else emptyMap()),actor,forcePdfImages)
            RecruitmentDb.update(db,"hr_offline_resume",id,mapOf("parseId" to parsed)+(if(retry)mapOf("revision" to record["revision"].toString().toInt()+1)else emptyMap()),actor)
            parsed
        }
        if(resolution!="manual")parsing.start(parseId)
        return detail(id,actor)
    }
    fun confirm(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","name","phone","resumeText","parseRevision","confirmed","resumeData","jobId","source","expectedApplicationRevision"))
        if(input["confirmed"]!=true)JobRules.fail("请核对收录资料及合法收取来源",400)
        val id=JobRules.positiveId(input["id"]);val name=RecruitmentRules.text(input,"name",80,true);val phone=ClaimRules.phone(input["phone"])
        return RecruitmentDb.tx{db->
            val record=row(id,actor,db,true)
            val jobId=JobRules.positiveId(if(input.containsKey("jobId"))input["jobId"]else record["jobId"],"应聘职位（请选择具体职位）")
            val source=if(input.containsKey("source"))RecruitmentRules.text(input,"source",200,true)else record["source"].toString()
            if(record["applicationRecordId"]!=null&&record["state"]!="awaiting_review"){
                if(record["jobId"].toString()!=jobId.toString()||record["source"]!=source)JobRules.fail("重复确认与原收录岗位或来源不一致",409)
                val previous=RecruitmentDb.row(db,"hr_candidate",JobRules.positiveId(record["candidateId"]),"id,name,contact_phone")
                if(previous["name"]!=name||previous["contactPhone"]!=phone)JobRules.fail("重复确认与原收录资料不一致",409)
                if(input.containsKey("resumeData")){
                    val app=RecruitmentDb.row(db,"hr_application",JobRules.positiveId(record["applicationRecordId"]),"id,resume_version_id")
                    val saved=RecruitmentDb.row(db,"hr_resume_version",JobRules.positiveId(app["resumeVersionId"]),"id,"+ResumeRecord.selectColumns)
                    if(ResumeRecord.fromRow(saved)!=ResumeRecord.confirmed(input["resumeData"],emptyMap(),name,phone))JobRules.fail("此简历已确认，修改内容请上传新版本",409)
                }
                return@tx mapOf("id" to record["applicationRecordId"],"duplicate" to true)
            }
            RecruitmentRules.checkRevision(record,input)
            if(record["state"]!="awaiting_review"||record["assetId"]==null||record["parseId"]==null)JobRules.fail("请先上传并执行解析或登记解析未完成状态",409)
            val parsed=RecruitmentDb.row(db,"hr_resume_parse",JobRules.positiveId(record["parseId"]),"id,state,revision,output::text as output",true)
            if(parsed["revision"].toString()!=input["parseRevision"]?.toString()||parsed["state"] !in setOf("needs_review","needs_manual","blocked","failed"))JobRules.fail("解析尚未结束或结果已变化，请重新核对",409)
            val output=RecruitmentDb.jsonMap(parsed["output"])
            val resumeData=ResumeRecord.confirmed(input["resumeData"],output,name,phone)
            val text=if(input.containsKey("resumeData")||output.containsKey("baseInfo"))ResumeRecord.resumeText(resumeData)else RecruitmentRules.text(input,"resumeText",60000).ifBlank{output["resumeText"]?.toString().orEmpty().ifBlank{(output["textBlocks"] as? List<*>)?.joinToString("\n"){RecruitmentDb.jsonMap(it)["text"].toString()}.orEmpty()}}
            if(text.length>60000)JobRules.fail("简历文字超出范围",400)
            HrAccess.requireEmployee(actor)
            merges.confirm(db,record,input,resumeData,text,name,phone,source,actor)?.let{return@tx it}
            val cid=JobRules.positiveId(record["candidateId"])
            RecruitmentDb.row(db,"hr_candidate",cid,"id",true)
            ApplicationDedup.requireNew(db,JobRules.positiveId(record["assetId"]),cid,phone)
            val job=RecruitmentDb.query(db,"select j.id,j.status,j.published_version_id,v.snapshot::text as snapshot from hr_job j join hr_job_version v on v.id=j.published_version_id and v.job_id=j.id where j.tenant_id=? and j.application_id=? and j.id=? for update of j",RecruitmentDb.scope+jobId).firstOrNull()?:JobRules.fail("职位尚未发布",409)
            if(job["status"]!="published")JobRules.fail("职位已停招，收录文件保留以便处理",409)
            val profile=ResumeRecord.profile(resumeData)+("source" to "hr_checked_offline")
            RecruitmentDb.update(db,"hr_candidate",cid,mapOf("name" to name,"profile" to RecruitmentDb.encode(profile),"contactPhone" to phone,"contactStatus" to "hr_checked","revision" to 2),actor)
            val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to cid,"assetId" to JobRules.positiveId(record["assetId"]),"versionNo" to 1,"profile" to RecruitmentDb.encode(profile),"resumeText" to text,"confirmed" to true,"confirmationSource" to "hr_checked_offline","parseId" to JobRules.positiveId(record["parseId"]),"contactPhone" to phone)+ResumeRecord.storage(resumeData,input.containsKey("resumeData")),actor)
            val policy=RecruitmentDb.query(db,"select id,snapshot::text as snapshot from hr_recruitment_policy where tenant_id=? and application_id=? and kind='job' and job_id=? and status='published' order by version_no desc limit 1",RecruitmentDb.scope+jobId).firstOrNull()
            val intakeMetadata=RecruitmentDb.jsonMap(RecruitmentDb.row(db,"hr_asset",JobRules.positiveId(record["assetId"]),"upload_context::text as upload_context")["uploadContext"])["mailCapture"]
            val snapshot=mapOf("sourceType" to ApplicationSource.offline(intakeMetadata),"collectorName" to record["founderName"],"job" to RecruitmentDb.jsonMap(job["snapshot"]),"profile" to profile,"resumeText" to text,"assetId" to record["assetId"],"policy" to policy?.let{RecruitmentDb.jsonMap(it["snapshot"])}.orEmpty(),"source" to "offline","offlineResumeId" to record["id"],"sourceDescription" to source,"intakeMetadata" to intakeMetadata,"contactPhone" to phone,"contactConfirmed" to true,"resumeData" to resumeData,"resumeFields" to ResumeRecord.fields(resumeData))
            val app=RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to cid,"jobId" to jobId,"jobVersionId" to JobRules.positiveId(job["publishedVersionId"]),"resumeVersionId" to resume,"policyId" to policy?.get("id")?.let{JobRules.positiveId(it)},"state" to "screening_pending","revision" to 1,"idempotencyKey" to "offline:$id","snapshot" to RecruitmentDb.encode(snapshot)),actor)
            ApplicationDedup.submitted(db,JobRules.positiveId(record["assetId"]),app,actor)
            RecruitmentDb.insert(db,"hr_application_event",mapOf("applicationRecordId" to app,"eventType" to "offline_imported","toState" to "screening_pending","reason" to source,"payload" to RecruitmentDb.encode(mapOf("confirmationSource" to "hr_checked_offline","offlineResumeId" to record["id"],"originalJobId" to record["jobId"],"originalSource" to record["source"],"jobId" to jobId.toString(),"source" to source))),actor)
            RecruitmentDb.update(db,"hr_offline_resume",id,mapOf("jobId" to jobId,"source" to source,"applicationRecordId" to app,"state" to "ready","revision" to record["revision"].toString().toInt()+1),actor)
            merges.attachHistory(db,app,record,actor)
            mapOf("id" to app.toString(),"duplicate" to false)
        }
    }
    fun code(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","hours"));val id=JobRules.positiveId(input["id"]);val hours=JobRules.integer(input["hours"]?:48,"有效小时",1,168)
        return RecruitmentDb.tx{db->val record=row(id,actor,db,true);RecruitmentRules.checkRevision(record,input)
            if(record["state"]!="ready"||record["claimedBy"]!=null)JobRules.fail("此收录不可生成绑定码",409)
            val facts=record["applicationRecordId"]?.let{screening(db,JobRules.positiveId(it),true)}.orEmpty()
            if(!OfflineIntakeState.canIssueCode(record+facts))JobRules.fail("请先完成初筛并通过初筛复核，再按需生成绑定码；HR也可继续线下推进",409)
            val candidate=RecruitmentDb.row(db,"hr_candidate",JobRules.positiveId(record["candidateId"]),"id,contact_phone")
            val phone=ClaimRules.phone(candidate["contactPhone"]);val expires=RecruitmentDb.now().plusHours(hours.toLong())
            val code=ClaimRules.unusedCode { value->
                val hash=auth.hash(value)
                // claim_hash is globally unique, so serialize this hash across all issuers.
                RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("claim-code:$hash"))
                RecruitmentDb.query(db,"select id from hr_offline_resume where claim_hash=? limit 1",listOf(hash)).isEmpty()
            }
            RecruitmentDb.update(db,"hr_offline_resume",id,mapOf("claimHash" to auth.hash(code),"claimCode" to code,"claimPhone" to phone,"expiresAt" to expires,"revision" to record["revision"].toString().toInt()+1),actor)
            RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "offline_resume","entityId" to id,"operation" to "issue_claim_code","reason" to "HR人工提供；重发自动撤销旧码","metadata" to RecruitmentDb.encode(mapOf("expiresAt" to expires.toString()+"Z"))),actor)
            mapOf("code" to code,"phone" to phone,"expiresAt" to expires.toString()+"Z","revision" to record["revision"].toString().toInt()+1)
        }
    }
    fun revoke(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision"));val id=JobRules.positiveId(input["id"])
        return RecruitmentDb.tx{db->val record=row(id,actor,db,true);RecruitmentRules.checkRevision(record,input);if(record["state"]=="claimed")JobRules.fail("已认领记录保留历史，不能撤销身份",409)
            RecruitmentDb.update(db,"hr_offline_resume",id,mapOf("claimHash" to null,"claimCode" to null,"expiresAt" to null,"revision" to record["revision"].toString().toInt()+1),actor);mapOf("ok" to true)}
    }
    fun delete(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","expectedApplicationRevision"));val id=JobRules.positiveId(input["id"])
        val keys=RecruitmentDb.tx{db->
            val record=row(id,actor,db,true);RecruitmentRules.checkRevision(record,input)
            if(record["state"] in setOf("ready","claimed"))JobRules.fail("已确认收录的记录请先撤回后再删除",409)
            val app=record["applicationRecordId"]?.let{raw->
                val application=merges.reviewApplication(db,JobRules.positiveId(raw),record,actor,true)
                RecruitmentRules.checkRevision(application,mapOf("expectedRevision" to input["expectedApplicationRevision"]),"投递")
                if(!OfflineReviewRules.canDeleteWithdrawn(record+screening(db,JobRules.positiveId(raw)))||application["candidateId"].toString()!=record["candidateId"].toString()||RecruitmentDb.jsonMap(application["snapshot"])["offlineResumeId"].toString()!=id.toString())JobRules.fail("仅已撤回且尚未重新推进或安排面试的收录可删除，请刷新后核对",409)
                application
            }
            record["parseId"]?.let{raw->
                val parseId=JobRules.positiveId(raw)
                val parsed=RecruitmentDb.row(db,"hr_resume_parse",parseId,"id,state,revision",true)
                if(parsed["state"] in setOf("pending","running"))JobRules.fail("简历正在排队或解析中，请待任务结束后删除",409)
                val active=RecruitmentDb.query(db,"select t.id from hr_agent_task t join hr_agent_step_execution s on s.id=t.call_id and s.tenant_id=t.tenant_id and s.application_id=t.application_id where s.tenant_id=? and s.application_id=? and s.source_type='candidate_resume' and s.source_id=? and s.source_revision=? and t.state in ('queued','running')",RecruitmentDb.scope+listOf(parseId,parsed["revision"])).isNotEmpty()
                if(active)JobRules.fail("简历解析任务尚未结束，请稍后删除",409)
                // Fence a late result from an interrupted parse while keeping extracted facts for audit.
                if(parsed["state"]=="unknown")RecruitmentDb.update(db,"hr_resume_parse",parseId,mapOf("state" to "cancelled","revision" to parsed["revision"].toString().toInt()+1,"leaseUntil" to null),actor)
            }
            if(app!=null){
                val appId=JobRules.positiveId(app["id"])
                OfferLifecycle.cancel(db,appId,"撤回后删除线下收录，原投递归档保留",actor)
                merges.cancelAi(db,appId,actor)
                RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "cancelled","leaseUntil" to null),"application_record_id=? and state in ('pending','running','blocked','failed','retry_wait')",listOf(appId),actor)
                applications.event(db,app,"offline_deleted","closed","HR删除已撤回的线下收录，清理独占简历文件，原投递及操作历史归档保留",actor,mapOf("offlineResumeId" to id.toString()))
                RecruitmentDb.update(db,"hr_application",appId,mapOf("archived" to true),actor)
            }
            RecruitmentDb.update(db,"hr_offline_resume",id,mapOf("archived" to true,"state" to "closed","claimHash" to null,"claimCode" to null,"expiresAt" to null,"revision" to record["revision"].toString().toInt()+1),actor)
            RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "offline_resume","entityId" to id,"operation" to "delete","reason" to (if(app!=null)"HR删除已撤回的线下收录，清理独占简历文件并归档原投递"else"HR删除未确认的线下收录记录及独占简历文件"),"metadata" to RecruitmentDb.encode(mapOf("previousState" to record["state"],"previousRevision" to record["revision"],"parseId" to record["parseId"],"applicationRecordId" to record["applicationRecordId"]))),actor)
            OfflineResumeDeletion.retire(db,id,actor)
        }
        val pending=OfflineResumeDeletion.discard(keys,assets)
        return mapOf("ok" to true,"fileCleanupPending" to pending)
    }
    fun claim(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("phone","code","confirmed"))
        if(actor.type!="candidate"||CandidateHolder.get().id!=actor.id||CandidateHolder.get().identityProvider !in setOf("wechat_mp","phone_sms"))JobRules.fail("请验证本人身份后认领",403)
        if(RecruitmentDb.query("select id from hr_candidate_identity where tenant_id=? and application_id=? and candidate_id=? and provider in ('wechat_mp','phone_sms')",RecruitmentDb.scope+actor.id).isEmpty())JobRules.fail("本人登录身份尚未关联",403)
        if(input["confirmed"]!=true)JobRules.fail("请确认这份线下简历属于本人",400)
        val phone=ClaimRules.phone(input["phone"])
        // Invalid syntax also consumes a rate-limit attempt. Failure must commit that counter.
        val code=try{ClaimRules.code(input["code"])}catch(e:com.zz.platform.sd.core.exception.ZZException){"INVALID"}
        val result=RecruitmentDb.tx{db->
            val now=RecruitmentDb.now()
            RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("claim-rate:${actor.id}"))
            val rate=RecruitmentDb.query(db,"select id,attempts,window_start from hr_claim_attempt where tenant_id=? and application_id=? and candidate_id=? for update",RecruitmentDb.scope+actor.id).firstOrNull()
            val count=if(rate==null||RecruitmentDb.instant(rate["windowStart"])<=now.minusMinutes(30))0 else rate["attempts"].toString().toInt()
            if(count>=10)return@tx mapOf("error" to 429)
            if(rate==null)RecruitmentDb.insert(db,"hr_claim_attempt",mapOf("candidateId" to actor.id,"windowStart" to now,"attempts" to 1),actor)
            else RecruitmentDb.update(db,"hr_claim_attempt",JobRules.positiveId(rate["id"]),mapOf("attempts" to count+1,"windowStart" to if(count==0)now else RecruitmentDb.instant(rate["windowStart"])),actor)
            val record=RecruitmentDb.query(db,"select $columns,claim_hash from hr_offline_resume where tenant_id=? and application_id=? and archived=false and claim_hash=? and claim_phone=? for update",RecruitmentDb.scope+listOf(auth.hash(code),phone)).firstOrNull()?:return@tx mapOf("error" to 400)
            if(record["state"]!="ready"||record["expiresAt"]==null||RecruitmentDb.instant(record["expiresAt"])<=now)return@tx mapOf("error" to 400)
            val facts=record["applicationRecordId"]?.let{screening(db,JobRules.positiveId(it),true)}.orEmpty()
            if(!OfflineIntakeState.canIssueCode(record+facts))return@tx mapOf("error" to 400)
            val policy=RecruitmentDb.query(db,"select id from hr_recruitment_policy where tenant_id=? and application_id=? and kind='privacy' and status='published' order by version_no desc limit 1",RecruitmentDb.scope).firstOrNull()?:JobRules.fail("招聘告知尚未发布",503)
            if(RecruitmentDb.query(db,"select id from hr_consent where tenant_id=? and application_id=? and candidate_id=? and policy_id=? and purpose='recruitment' and accepted=true",RecruitmentDb.scope+listOf(actor.id,JobRules.positiveId(policy["id"]))).isEmpty())JobRules.fail("请先阅读并同意最新招聘资料告知",409)
            val old=JobRules.positiveId(record["candidateId"]);val appId=JobRules.positiveId(record["applicationRecordId"])
            val app=RecruitmentDb.row(db,"hr_application",appId,ApplicationService.APP_COLUMNS,true)
            // Lock both owners in a stable order, preserving existing identities and other applications.
            listOf(old,actor.id).sorted().forEach{RecruitmentDb.row(db,"hr_candidate",it,"id",true)}
            if(app["candidateId"].toString()!=old.toString()||RecruitmentDb.query(db,"select id from hr_candidate_identity where tenant_id=? and application_id=? and candidate_id=?",RecruitmentDb.scope+old).isNotEmpty()||RecruitmentDb.query(db,"select id from hr_candidate_session where tenant_id=? and application_id=? and candidate_id=?",RecruitmentDb.scope+old).isNotEmpty())JobRules.fail("该收录已有身份关联，请联系HR核查",409)
            if(RecruitmentDb.query(db,"select id from hr_application where tenant_id=? and application_id=? and candidate_id=? and job_id=? and state not in ('withdrawn','closed','hired','not_hired')",RecruitmentDb.scope+listOf(actor.id,JobRules.positiveId(app["jobId"]))).isNotEmpty())JobRules.fail("本人已有该职位的有效申请，请联系HR处理重复收录",409)
            if(RecruitmentDb.query(db,"select id,state from hr_resume_parse where tenant_id=? and application_id=? and candidate_id=? for update",RecruitmentDb.scope+old).any{it["state"]=="running"})JobRules.fail("简历解析中，请稍后认领",409)
            if(RecruitmentDb.query(db,"select a.id from hr_appointment a join hr_appointment b on b.candidate_id=? and b.tenant_id=a.tenant_id and b.application_id=a.application_id where a.tenant_id=? and a.application_id=? and a.application_record_id=? and a.state='confirmed' and b.state='confirmed' and a.start_at<b.end_at+interval '10 minutes' and a.end_at>b.start_at-interval '10 minutes' limit 1",listOf(actor.id)+RecruitmentDb.scope+appId).isNotEmpty())JobRules.fail("本人已有冲突面试，请联系HR改期后认领",409)
            if(RecruitmentDb.query(db,"select id from hr_notification_task where tenant_id=? and application_id=? and application_record_id=? and recipient_kind='candidate' and state in ('running','unknown')",RecruitmentDb.scope+appId).isNotEmpty())JobRules.fail("通知正在处理或结果待核查，请HR核查后认领",409)
            val resumes=RecruitmentDb.query(db,"select id from hr_resume_version where tenant_id=? and application_id=? and candidate_id=? order by version_no",RecruitmentDb.scope+old)
            var version=RecruitmentDb.query(db,"select coalesce(max(version_no),0) as n from hr_resume_version where tenant_id=? and application_id=? and candidate_id=?",RecruitmentDb.scope+actor.id).first()["n"].toString().toInt()
            resumes.forEach{RecruitmentDb.update(db,"hr_resume_version",JobRules.positiveId(it["id"]),mapOf("candidateId" to actor.id,"versionNo" to ++version,"confirmationSource" to "candidate_claim"),actor)}
            for(table in listOf("hr_asset","hr_resume_parse","hr_interview","hr_appointment"))RecruitmentDb.updateWhere(db,table,mapOf("candidateId" to actor.id),"candidate_id=?",listOf(old),actor)
            RecruitmentDb.updateWhere(db,"hr_asset_ticket",mapOf("usedAt" to now),"candidate_id=? and used_at is null",listOf(old),actor)
            RecruitmentDb.updateWhere(db,"hr_appointment_participant",mapOf("participantId" to actor.id),"kind='candidate' and participant_id=?",listOf(old),actor)
            RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("recipientId" to actor.id),"application_record_id=? and recipient_kind='candidate' and recipient_id=? and (channel='in_app' or state in ('pending','blocked','failed','retry_wait'))",listOf(appId,old),actor)
            val current=RecruitmentDb.row(db,"hr_candidate",actor.id,"id,name,profile::text as profile,revision")
            val existingProfile=RecruitmentDb.jsonMap(current["profile"])
            val adoptedName=current["name"]?.toString()?.takeIf{it.isNotBlank()}?:RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(app["snapshot"])["profile"])["name"]?.toString().orEmpty()
            RecruitmentDb.update(db,"hr_candidate",actor.id,mapOf("name" to adoptedName,"profile" to RecruitmentDb.encode(existingProfile+("name" to adoptedName)),"contactPhone" to phone,"contactStatus" to "self_confirmed","contactConfirmedAt" to now,"revision" to current["revision"].toString().toInt()+1),actor)
            RecruitmentDb.update(db,"hr_application",appId,mapOf("candidateId" to actor.id),actor)
            // Identity association does not change the pinned resume/job or invalidate pending scheduling/AI revisions.
            RecruitmentDb.insert(db,"hr_application_event",mapOf("applicationRecordId" to appId,"eventType" to "offline_claimed","fromState" to app["state"],"toState" to app["state"],"reason" to "本人通过公众号与HR单次码认领线下简历","payload" to RecruitmentDb.encode(mapOf("offlineResumeId" to record["id"],"originalCandidateId" to old.toString()))),actor)
            RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "pending","availableAt" to now,"errorCode" to null,"errorMessage" to null),"application_record_id=? and recipient_kind='candidate' and recipient_id=? and state='blocked' and error_code='WECHAT_IDENTITY_UNBOUND'",listOf(appId,actor.id),actor)
            RecruitmentDb.update(db,"hr_offline_resume",JobRules.positiveId(record["id"]),mapOf("claimHash" to null,"claimCode" to null,"state" to "claimed","claimedBy" to actor.id,"claimedAt" to now,"revision" to record["revision"].toString().toInt()+1),actor)
            RecruitmentDb.update(db,"hr_candidate",old,mapOf("status" to "archived"),actor)
            RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "offline_resume","entityId" to JobRules.positiveId(record["id"]),"operation" to "candidate_claim","reason" to "单次码与手机号匹配；仅迁移对应收录","metadata" to RecruitmentDb.encode(mapOf("applicationId" to appId.toString(),"originalCandidateId" to old.toString(),"candidateId" to actor.id.toString()))),actor)
            mapOf("id" to appId.toString(),"claimed" to true)
        }
        if(result["error"]==429)JobRules.fail("认领尝试次数已达上限，请30分钟后重试",429)
        if(result["error"]!=null)JobRules.fail("手机号或绑定码无效、已使用或已过期",400)
        return result
    }
}
