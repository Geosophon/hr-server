package com.zz.platform.sd.hr.offer

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component

@Component
class OfferService(private val applications:ApplicationService,private val assets:AssetService) {
    companion object {
        const val COLS="id,application_record_id,candidate_id,job_id,owner_id,owner_name,state,revision,draft_data::text as draft_data,current_version_id,approval_round_id,approved_revision,approved_by,approved_name,approved_at,approval_reason,internal_note,found_time,update_time"
        const val VCOLS="id,offer_id,version_no,snapshot::text as snapshot,template_version_id,state,sent_at,expires_at,response,response_source,responded_at,recorded_at,response_actor_id,response_actor_type,response_method,response_note,proof_asset_ids::text as proof_asset_ids,revoked_at,revocation_reason,cancellation_party"
    }
    private fun audit(db:AnylineService<*>,offer:Map<String,Any?>,op:String,reason:String,actor:RecruitmentDb.Actor,extra:Map<String,Any?> = emptyMap()) {
        RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "offer","entityId" to JobRules.positiveId(offer["id"]),"operation" to op,"reason" to reason,"metadata" to RecruitmentDb.encode(extra)),actor)
    }
    private fun bump(db:AnylineService<*>,offer:Map<String,Any?>,data:Map<String,Any?>,actor:RecruitmentDb.Actor) {
        RecruitmentDb.update(db,"hr_offer",JobRules.positiveId(offer["id"]),data+("revision" to offer["revision"].toString().toInt()+1),actor)
    }
    private fun stage(db:AnylineService<*>,app:Map<String,Any?>,offer:Map<String,Any?>,state:String,actor:RecruitmentDb.Actor,versionId:Any?=offer["currentVersionId"]) {
        val target=if(state=="draft")"offer_pending"else "offer_$state"
        applications.event(db,app,"offer_$state",target,"",actor,mapOf("offerId" to offer["id"],"versionId" to versionId,"publicLabel" to OfferRules.applicationLabels[target]))
    }
    private fun eligible(db:AnylineService<*>,app:Map<String,Any?>) {
        if(app["state"] !in setOf("interview_passed","decision_pending","offer_pending","offer_declined","offer_expired","offer_revoked"))JobRules.fail("此投递尚未通过面试或不在可发 Offer 阶段",409)
        val result=app["latestInterviewResultId"]?.let{RecruitmentDb.row(db,"hr_interview_result",JobRules.positiveId(it),"id,application_record_id,conclusion,round_no")}
        if(result==null||result["applicationRecordId"].toString()!=app["id"].toString()||result["conclusion"]!="pass"||result["roundNo"].toString()!=app["currentRoundNo"].toString())JobRules.fail("缺少当前轮次正式通过结果",409)
        val id=JobRules.positiveId(app["id"])
        if(RecruitmentDb.query(db,"select id from hr_schedule_proposal where tenant_id=? and application_id=? and application_record_id=? and state in ('awaiting_interviewer','awaiting_candidate') and expires_at>? union all select id from hr_appointment where tenant_id=? and application_id=? and application_record_id=? and state in ('confirmed','proposed')",RecruitmentDb.scope+listOf(id,RecruitmentDb.now())+RecruitmentDb.scope+id).isNotEmpty())JobRules.fail("仍有后续面试安排，请先完成或取消",409)
    }
    private fun locked(db:AnylineService<*>,id:Long,actor:RecruitmentDb.Actor,roles:Set<String> = OfferApprovalRules.readers):Pair<Map<String,Any?>,Map<String,Any?>> {
        val ref=RecruitmentDb.row(db,"hr_offer",id,"id,application_record_id")
        val app=OfferApproval.application(db,JobRules.positiveId(ref["applicationRecordId"]),actor,true,roles)
        if(actor.type=="employee")HrAccess.requireEmployee(actor)
        return app to RecruitmentDb.row(db,"hr_offer",id,COLS,true)
    }
    private fun check(offer:Map<String,Any?>,app:Map<String,Any?>,input:Map<String,Any?>) {
        RecruitmentRules.checkRevision(offer,input)
        if(input["expectedApplicationRevision"]!=null&&app["revision"].toString()!=input["expectedApplicationRevision"].toString())JobRules.fail("投递已变化，请刷新",409)
    }
    private fun info(app:Map<String,Any?>):Map<String,Any?> {
        val snap=RecruitmentDb.jsonMap(app["snapshot"]);val profile=RecruitmentDb.jsonMap(snap["profile"]);val job=RecruitmentDb.jsonMap(snap["job"])
        return mapOf("candidateName" to profile["name"],"jobTitle" to job["title"],"jobVersionId" to app["jobVersionId"])
    }
    private fun attachmentIds(value:Any?):List<Long> {
        if(value==null)return emptyList()
        val list=value as? List<*>?:JobRules.fail("附件格式无效",400)
        if(list.size>10)JobRules.fail("附件最多10份",400)
        return list.map{JobRules.positiveId(it)}.distinct()
    }
    private fun attachments(db:AnylineService<*>,offer:Map<String,Any?>,value:Any?,proof:Boolean=false):List<Map<String,Any?>> = attachmentIds(value).map { id->
        val asset=RecruitmentDb.row(db,"hr_asset",id,"id,candidate_id,kind,status,file_name,upload_context::text as upload_context")
        val context=RecruitmentDb.jsonMap(asset["uploadContext"])
        if(asset["candidateId"].toString()!=offer["candidateId"].toString()||asset["kind"]!=(if(proof)"offer_proof"else"offer_document")||asset["status"]!="validated"||context["offerId"].toString()!=offer["id"].toString())JobRules.fail("附件不属于此 Offer 或用途错误",403)
        mapOf("id" to asset["id"],"fileName" to asset["fileName"])
    }
    private fun validateDraft(db:AnylineService<*>,offer:Map<String,Any?>,app:Map<String,Any?>,complete:Boolean):Map<String,Any?> {
        val data=OfferRules.data(RecruitmentDb.jsonMap(offer["draftData"]),complete)
        data["templateVersionId"]?.let{RecruitmentDb.row(db,"hr_offer_template_version",JobRules.positiveId(it),"id,template_id")}
        val files=attachments(db,offer,data["attachmentIds"])
        val rendered=OfferDocument.render(OfferDocument.read(data["documentJson"],data["body"].toString()),data+info(app),complete)
        return data+info(app)+mapOf("body" to OfferDocument.text(rendered),"attachments" to files)+(if(data["documentJson"]==null)emptyMap()else mapOf("documentJson" to rendered,"contentFormat" to OfferDocument.FORMAT,"documentHtml" to OfferDocument.html(rendered),"documentHash" to OfferDocument.hash(rendered),"rendererVersion" to OfferDocument.RENDERER))
    }
    fun save(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","applicationRecordId","expectedRevision","expectedApplicationRevision","data","internalNote"))
        HrAccess.requireEmployee(actor)
        return RecruitmentDb.tx { db->
            val existing=input["id"]?.let{RecruitmentDb.row(db,"hr_offer",JobRules.positiveId(it),"id,application_record_id")}
            val appId=JobRules.positiveId(existing?.get("applicationRecordId")?:input["applicationRecordId"])
            val app=applications.managed(db,appId,actor,true)
            if(input["expectedApplicationRevision"]==null||app["revision"].toString()!=input["expectedApplicationRevision"].toString())JobRules.fail("投递已变化，请刷新",409)
            eligible(db,app)
            val old=RecruitmentDb.query(db,"select $COLS from hr_offer where tenant_id=? and application_id=? and application_record_id=? for update",RecruitmentDb.scope+appId).firstOrNull()
            if(existing==null&&old!=null)JobRules.fail("此投递已有 Offer，请从详情编辑或重发",409)
            if(old!=null){RecruitmentRules.checkRevision(old,input);if(old["state"]!="draft")JobRules.fail("已发文书不能修改，请撤销后重发",409);OfferApproval.editable(db,old,actor);OfferApproval.close(db,old,"invalidated",actor);OfferApprovalNotifications.cancel(db,JobRules.positiveId(old["id"]),actor)}
            val raw=input["data"]?.let{if(it !is Map<*,*>)JobRules.fail("Offer 内容格式无效",400);RecruitmentDb.jsonMap(it)}?:emptyMap()
            val data=OfferRules.data(raw)
            val note=RecruitmentRules.text(input,"internalNote",2000)
            val oid=old?.let{JobRules.positiveId(it["id"])}?:RecruitmentDb.insert(db,"hr_offer",mapOf("applicationRecordId" to appId,"candidateId" to JobRules.positiveId(app["candidateId"]),"jobId" to JobRules.positiveId(app["jobId"]),"ownerId" to actor.id,"ownerName" to actor.name,"state" to "draft","revision" to 1,"draftData" to RecruitmentDb.encode(data),"internalNote" to note),actor)
            val offer=RecruitmentDb.row(db,"hr_offer",oid,COLS)
            attachments(db,offer,data["attachmentIds"])
            data["templateVersionId"]?.let{val version=RecruitmentDb.row(db,"hr_offer_template_version",JobRules.positiveId(it),"id,template_id");val template=RecruitmentDb.row(db,"hr_offer_template",JobRules.positiveId(version["templateId"]),"id,status");if(template["status"]!="enabled")JobRules.fail("模板已停用，请选择有效模板",409)}
            if(old!=null)bump(db,old,mapOf("draftData" to RecruitmentDb.encode(data),"internalNote" to note,"approvedRevision" to null,"approvedBy" to null,"approvedAt" to null),actor)
            RecruitmentDb.update(db,"hr_application",appId,mapOf("currentOfferId" to oid),actor)
            audit(db,offer,"save_draft","",actor)
            mapOf("id" to oid.toString())
        }
    }
    fun preview(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","data"))
        return RecruitmentDb.tx{db->val (app,offer)=locked(db,JobRules.positiveId(input["id"]),actor);val data=OfferRules.data(RecruitmentDb.jsonMap(input["data"]?:offer["draftData"]));val doc=OfferDocument.render(OfferDocument.read(data["documentJson"],data["body"].toString()),data+info(app),false);mapOf("body" to OfferDocument.text(doc),"documentJson" to doc,"documentHtml" to OfferDocument.html(doc),"documentHash" to OfferDocument.hash(doc))}
    }
    fun submitApproval(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","expectedApplicationRevision"))
        return RecruitmentDb.tx { db->
            val (app,offer)=locked(db,JobRules.positiveId(input["id"]),actor,setOf(HrAccess.RECRUITER));check(offer,app,input);eligible(db,app)
            if(offer["state"]!="draft")JobRules.fail("只能提交当前草稿",409)
            OfferApproval.editable(db,offer,actor)
            val prior=OfferApproval.current(db,offer,true)
            if(prior?.get("status")=="approved"&&offer["approvedRevision"].toString()==offer["revision"].toString())JobRules.fail("当前内容已审批通过",409)
            val chain=OfferApprovalRules.chain(OfferApproval.grants(db,actor,JobRules.positiveId(offer["jobId"])))
            val data=validateDraft(db,offer,app,true)
            val n=RecruitmentDb.query(db,"select coalesce(max(round_no),0)+1 as n from hr_offer_approval_round where tenant_id=? and application_id=? and offer_id=?",RecruitmentDb.scope+JobRules.positiveId(offer["id"])).single()["n"].toString().toInt()
            val rid=RecruitmentDb.insert(db,"hr_offer_approval_round",mapOf("offerId" to JobRules.positiveId(offer["id"]),"roundNo" to n,"initiatorId" to actor.id,"initiatorName" to actor.name,"sourceRevision" to offer["revision"].toString().toInt(),"roleChain" to RecruitmentDb.encode(chain),"currentNode" to 0,"status" to "pending","contentSnapshot" to RecruitmentDb.encode(data),"contentHash" to OfferApprovalRules.hash(data),"submittedAt" to RecruitmentDb.now()),actor)
            bump(db,offer,mapOf("approvalRoundId" to rid,"approvedRevision" to null,"approvedBy" to null,"approvedName" to null,"approvedAt" to null,"approvalReason" to null),actor)
            OfferApproval.event(db,offer,RecruitmentDb.row(db,"hr_offer_approval_round",rid,OfferApproval.COLS),"submitApproval","",actor,0)
            mapOf("ok" to true)
        }
    }
    fun approve(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> = approvalAction(input,actor,"approve")
    fun approvalAction(input:Map<String,Any?>,actor:RecruitmentDb.Actor,action:String):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","expectedApplicationRevision","reason"))
        val reason=RecruitmentRules.text(input,"reason",2000,action!="approve")
        return RecruitmentDb.tx { db->
            val (app,offer)=locked(db,JobRules.positiveId(input["id"]),actor);check(offer,app,input);eligible(db,app)
            if(offer["state"]!="draft")JobRules.fail("只能审批当前草稿",409)
            val round=OfferApproval.current(db,offer,true)?:JobRules.fail("请先提交审批",409)
            if(round["status"]!="pending")JobRules.fail("当前没有待处理审批节点",409)
            val chain=OfferApprovalRules.chain(round["roleChain"]);val node=round["currentNode"].toString().toInt()
            OfferApproval.requireRole(db,actor,JobRules.positiveId(offer["jobId"]),chain[node])
            val history=OfferApproval.events(db,offer);val assignment=OfferApprovalRules.assignment(round,history)
            if(assignment.personal){
                val recipient=assignment.recipient?:JobRules.fail("无法核实原审批处理人，请核查审批历史",409)
                if(recipient.id!=actor.id)JobRules.fail("退回节点仅原处理人可处理",403)
            }
            val data=validateDraft(db,offer,app,false)
            if(OfferApprovalRules.hash(data)!=round["contentHash"])JobRules.fail("审批内容已变化，请重新提交",409)
            val target=OfferApprovalRules.move(chain,node,action,reason)
            val recipient=when(action){
                "returnApproval"->if(node==0)OfferApprovalRules.initiator(round)else OfferApprovalRules.previousHandler(round,history,target.node)
                "rejectApproval"->OfferApprovalRules.initiator(round)
                else->null
            }
            if(action in setOf("returnApproval","rejectApproval")&&recipient==null)JobRules.fail("无法核实返回的原处理人，请核查审批历史",409)
            RecruitmentDb.update(db,"hr_offer_approval_round",JobRules.positiveId(round["id"]),mapOf("status" to target.status,"currentNode" to target.node,"completedAt" to if(target.status=="pending")null else RecruitmentDb.now()),actor)
            val changes=if(target.status=="approved"){
                validateDraft(db,offer,app,true)
                val old=RecruitmentDb.query(db,"select id,decision,published from hr_hiring_decision where tenant_id=? and application_id=? and application_record_id=? for update",RecruitmentDb.scope+JobRules.positiveId(app["id"])).firstOrNull()
                if(old?.get("published")==true&&old["decision"]!="hire")JobRules.fail("已有不录用决定",409)
                val decision=mapOf("applicationRecordId" to JobRules.positiveId(app["id"]),"decision" to "hire","reason" to reason.ifBlank{"Offer固定角色审批通过"},"sourceRevision" to app["revision"].toString().toInt(),"published" to true)
                if(old==null)RecruitmentDb.insert(db,"hr_hiring_decision",decision,actor)else if(old["published"]!=true)RecruitmentDb.update(db,"hr_hiring_decision",JobRules.positiveId(old["id"]),decision,actor)
                stage(db,app,offer,"draft",actor)
                mapOf("approvedRevision" to offer["revision"].toString().toInt()+1,"approvedBy" to actor.id,"approvedName" to actor.name,"approvedAt" to RecruitmentDb.now(),"approvalReason" to reason)
            }else mapOf("approvedRevision" to null)
            bump(db,offer,changes,actor)
            OfferApproval.event(db,offer,round,action,reason,actor,if(target.status in setOf("returned","rejected"))null else target.node,recipient)
            mapOf("ok" to true)
        }
    }
    private fun notify(db:AnylineService<*>,app:Map<String,Any?>,offer:Map<String,Any?>,vid:Long,event:String,actor:RecruitmentDb.Actor) {
        for(channel in listOf("in_app","wechat"))RecruitmentDb.insert(db,"hr_notification_task",mapOf("applicationRecordId" to JobRules.positiveId(app["id"]),"offerId" to JobRules.positiveId(offer["id"]),"offerVersionId" to vid,"eventType" to event,"recipientKind" to "candidate","recipientId" to JobRules.positiveId(app["candidateId"]),"channel" to channel,"state" to "pending","dedupeKey" to "$event:$vid:$channel","payload" to RecruitmentDb.encode(mapOf("title" to if(event=="offer_sent")"录用 Offer 待确认"else"Offer 状态已更新","text" to "请查看本人投递详情及最新 Offer 状态。")),"availableAt" to RecruitmentDb.now()),actor)
    }
    fun send(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","expectedApplicationRevision"))
        return RecruitmentDb.tx { db->val (app,offer)=locked(db,JobRules.positiveId(input["id"]),actor,setOf(HrAccess.RECRUITER));check(offer,app,input);eligible(db,app)
            if(offer["state"]!="draft"||offer["approvedRevision"]?.toString()!=offer["revision"].toString()||app["state"]!="offer_pending")JobRules.fail("请先完成固定角色审批",409)
            val approval=OfferApproval.current(db,offer,true)
            if(approval?.get("status")!="approved")JobRules.fail("请先完成固定角色审批",409)
            var data=validateDraft(db,offer,app,true)
            if(OfferApprovalRules.hash(data)!=approval["contentHash"])JobRules.fail("条款与审批内容不一致，请重新提交",409)
            if(RecruitmentDb.jsonMap(offer["draftData"])["documentJson"]!=null){
                val prepared=RecruitmentDb.query(db,"select id from hr_offer_document_task where tenant_id=? and application_id=? and source_scope='draft' and source_id=? and source_revision=? and content_hash=? and render_version=? and draft=false and state='succeeded' order by found_time desc limit 1",RecruitmentDb.scope+listOf(JobRules.positiveId(offer["id"]),offer["revision"].toString().toInt(),data["documentHash"],OfferDocument.RENDERER)).firstOrNull()?:JobRules.fail("请先生成当前审批版本的正式PDF和Word文书",409)
                data=data+("documentExportId" to prepared["id"])
            }
            val n=RecruitmentDb.query(db,"select coalesce(max(version_no),0)+1 as n from hr_offer_version where tenant_id=? and application_id=? and offer_id=?",RecruitmentDb.scope+JobRules.positiveId(offer["id"])).first()["n"].toString().toInt()
            val vid=RecruitmentDb.insert(db,"hr_offer_version",mapOf("offerId" to JobRules.positiveId(offer["id"]),"versionNo" to n,"snapshot" to RecruitmentDb.encode(data),"templateVersionId" to data["templateVersionId"]?.let{JobRules.positiveId(it)},"state" to "sent","sentAt" to RecruitmentDb.now(),"expiresAt" to RecruitmentDb.instant(data["expiresAt"])),actor)
            OfferApprovalNotifications.cancel(db,JobRules.positiveId(offer["id"]),actor)
            bump(db,offer,mapOf("state" to "sent","currentVersionId" to vid),actor);stage(db,app,offer,"sent",actor,vid);notify(db,app,offer,vid,"offer_sent",actor);audit(db,offer,"send","",actor,mapOf("versionId" to vid.toString()))
            mapOf("ok" to true,"versionId" to vid.toString())
        }
    }
    fun respond(input:Map<String,Any?>,actor:RecruitmentDb.Actor,offline:Boolean=false):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","versionId","expectedRevision","expectedApplicationRevision","decision","reason")+if(offline)setOf("respondedAt","method","proofAssetIds")else emptySet())
        if(!offline&&actor.type!="candidate")JobRules.fail("请使用本人应聘身份回复",403)
        val decision=input["decision"]?.toString();if(decision !in setOf("accepted","declined"))JobRules.fail("请选择接受或拒绝",400)
        val reason=RecruitmentRules.text(input,"reason",2000,offline)
        val method=if(offline)RecruitmentRules.text(input,"method",40,true)else "online"
        if(offline&&method !in setOf("phone","wechat","email","other"))JobRules.fail("请选择线下确认方式",400)
        return RecruitmentDb.tx { db->val (app,offer)=locked(db,JobRules.positiveId(input["id"]),actor,if(offline)setOf(HrAccess.RECRUITER)else setOf(HrAccess.RECRUITER,HrAccess.APPROVER))
            if(offer["currentVersionId"].toString()!=input["versionId"].toString())JobRules.fail("此版本已失效，请查看最新 Offer",409)
            val vid=JobRules.positiveId(input["versionId"]);val version=RecruitmentDb.row(db,"hr_offer_version",vid,VCOLS,true)
            val source=if(offline)"hr"else"candidate"
            if(version["state"]==decision&&version["response"]==decision&&version["responseSource"]==source&&version["responseActorId"].toString()==actor.id.toString())return@tx mapOf("ok" to true,"duplicate" to true)
            check(offer,app,input);OfferRules.responseAllowed(offer["state"],version["expiresAt"])
            if(app["state"]!="offer_sent")JobRules.fail("投递已变化，不能回复旧 Offer",409)
            val now=RecruitmentDb.now();val replied=if(offline)RecruitmentDb.instant(input["respondedAt"])else now
            if(replied>now||replied<RecruitmentDb.instant(version["sentAt"]))JobRules.fail("实际回复时间须在发出与登记时间之间",400)
            val proof=if(offline)attachmentIds(input["proofAssetIds"])else emptyList();attachments(db,offer,proof,true)
            RecruitmentDb.update(db,"hr_offer_version",vid,mapOf("state" to decision,"response" to decision,"responseSource" to source,"respondedAt" to replied,"recordedAt" to now,"responseActorId" to actor.id,"responseActorType" to actor.type,"responseMethod" to method,"responseNote" to reason,"proofAssetIds" to RecruitmentDb.encode(proof.map{it.toString()})),actor)
            bump(db,offer,mapOf("state" to decision),actor);OfferLifecycle.cancelInvitations(db,JobRules.positiveId(offer["id"]),actor);stage(db,app,offer,decision!!,actor);audit(db,offer,"response",reason,actor,mapOf("versionId" to vid.toString(),"source" to source,"decision" to decision))
            mapOf("ok" to true)
        }
    }
    fun change(input:Map<String,Any?>,actor:RecruitmentDb.Actor,action:String):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","expectedApplicationRevision","reason","party"))
        val reason=RecruitmentRules.text(input,"reason",2000,true)
        return RecruitmentDb.tx { db->val pair=locked(db,JobRules.positiveId(input["id"]),actor,if(action=="cancelAcceptance")setOf(HrAccess.APPROVER)else setOf(HrAccess.RECRUITER));var app=pair.first;var offer=pair.second;check(offer,app,input)
            if(action=="reopen"&&offer["state"]=="sent"){
                val version=RecruitmentDb.row(db,"hr_offer_version",JobRules.positiveId(offer["currentVersionId"]),VCOLS,true)
                if(OfferRules.effective(version["state"],version["expiresAt"])=="expired"&&app["state"]=="offer_sent"){
                    RecruitmentDb.update(db,"hr_offer_version",JobRules.positiveId(version["id"]),mapOf("state" to "expired"),RecruitmentDb.system);bump(db,offer,mapOf("state" to "expired"),RecruitmentDb.system);stage(db,app,offer,"expired",RecruitmentDb.system);audit(db,offer,"expire","回复截止时间已到",RecruitmentDb.system)
                    app=applications.owned(db,JobRules.positiveId(app["id"]),actor);offer=RecruitmentDb.row(db,"hr_offer",JobRules.positiveId(offer["id"]),COLS)
                }
            }
            if(app["state"] in RecruitmentRules.terminal||app["state"] !in (OfferRules.applicationLabels.keys+setOf("interview_passed","decision_pending")))JobRules.fail("投递已结束或离开 Offer 阶段",409)
            val oid=JobRules.positiveId(offer["id"])
            OfferApproval.close(db,offer,"cancelled",actor)
            when(action) {
                "reopen"->{if(offer["state"] !in setOf("declined","expired","revoked"))JobRules.fail("只能重发已拒绝、过期或撤销的 Offer",409);eligible(db,app)
                    val old=offer["currentVersionId"]?.let{RecruitmentDb.row(db,"hr_offer_version",JobRules.positiveId(it),VCOLS,true)}
                    val copy=RecruitmentDb.jsonMap(old?.get("snapshot")?:offer["draftData"]).filterKeys{it in OfferRules.fields}
                    bump(db,offer,mapOf("state" to "draft","approvalRoundId" to null,"draftData" to RecruitmentDb.encode(copy),"approvedRevision" to null,"approvedBy" to null,"approvedAt" to null),actor);stage(db,app,offer,"draft",actor)
                }
                "exitToInterview"->{if(offer["state"] !in setOf("draft","declined","expired","revoked"))JobRules.fail("请先撤销待回复 Offer 或取消已接受录用",409)
                    bump(db,offer,mapOf("state" to "revoked","approvedRevision" to null),actor);applications.event(db,app,"offer_exit","interview_passed","",actor,mapOf("publicLabel" to "返回面试流程"));RecruitmentDb.update(db,"hr_application",JobRules.positiveId(app["id"]),mapOf("currentOfferId" to null),actor)
                }
                "revoke","cancelAcceptance"->{if(action=="cancelAcceptance"){if(offer["state"]!="accepted")JobRules.fail("当前 Offer 尚未接受",409);if(input["party"] !in setOf("candidate","company"))JobRules.fail("请选择取消主体",400)}else if(offer["state"] !in setOf("draft","sent"))JobRules.fail("只能撤销草稿或待回复 Offer",409)
                    offer["currentVersionId"]?.let{raw->val version=RecruitmentDb.row(db,"hr_offer_version",JobRules.positiveId(raw),VCOLS,true);if(version["state"] in setOf("sent","accepted"))RecruitmentDb.update(db,"hr_offer_version",JobRules.positiveId(raw),mapOf("state" to "revoked","revokedAt" to RecruitmentDb.now(),"revocationReason" to reason,"cancellationParty" to input["party"]),actor)}
                    bump(db,offer,mapOf("state" to "revoked","approvedRevision" to null),actor);stage(db,app,offer,"revoked",actor)
                }
                else->JobRules.fail("操作无效",400)
            }
            OfferLifecycle.cancelInvitations(db,oid,actor);audit(db,offer,action,reason,actor,mapOf("party" to input["party"]))
            mapOf("ok" to true)
        }
    }
    fun expireDue() {
        val due=RecruitmentDb.query("select o.id from hr_offer o join hr_offer_version v on v.id=o.current_version_id and v.offer_id=o.id where o.tenant_id=? and o.application_id=? and o.state='sent' and v.expires_at<=? order by v.expires_at limit 100",RecruitmentDb.scope+RecruitmentDb.now())
        for(item in due)RecruitmentDb.tx{db->
            val ref=RecruitmentDb.row(db,"hr_offer",JobRules.positiveId(item["id"]),"id,application_record_id")
            val app=RecruitmentDb.row(db,"hr_application",JobRules.positiveId(ref["applicationRecordId"]),ApplicationService.APP_COLUMNS,true)
            val offer=RecruitmentDb.row(db,"hr_offer",JobRules.positiveId(item["id"]),COLS,true)
            if(offer["state"]!="sent")return@tx
            val version=RecruitmentDb.row(db,"hr_offer_version",JobRules.positiveId(offer["currentVersionId"]),VCOLS,true)
            if(OfferRules.effective(version["state"],version["expiresAt"])!="expired")return@tx
            RecruitmentDb.update(db,"hr_offer_version",JobRules.positiveId(version["id"]),mapOf("state" to "expired"),RecruitmentDb.system);bump(db,offer,mapOf("state" to "expired"),RecruitmentDb.system);OfferLifecycle.cancelInvitations(db,JobRules.positiveId(offer["id"]),RecruitmentDb.system)
            if(app["state"]=="offer_sent")stage(db,app,offer,"expired",RecruitmentDb.system)
            audit(db,offer,"expire","回复截止时间已到",RecruitmentDb.system)
        }
    }
    fun detail(input:Map<String,Any?>,actor:RecruitmentDb.Actor,candidate:Boolean=false):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","applicationRecordId","versionId"))
        if(candidate&&actor.type!="candidate")JobRules.fail("候选人身份无效",403)
        val db=RecruitmentDb.db()
        val ref=if(input["id"]!=null)RecruitmentDb.row(db,"hr_offer",JobRules.positiveId(input["id"]),COLS)else {
            val aid=JobRules.positiveId(input["applicationRecordId"]);val app=OfferApproval.application(db,aid,actor)
            if(!candidate)HrAccess.requireEmployee(actor)
            RecruitmentDb.query(db,"select $COLS from hr_offer where tenant_id=? and application_id=? and application_record_id=?",RecruitmentDb.scope+aid).firstOrNull()?:return emptyMap()
        }
        val app=OfferApproval.application(db,JobRules.positiveId(ref["applicationRecordId"]),actor)
        if(!candidate)HrAccess.requireEmployee(actor)
        val rows=RecruitmentDb.query(db,"select $VCOLS from hr_offer_version where tenant_id=? and application_id=? and offer_id=? order by version_no desc",RecruitmentDb.scope+JobRules.positiveId(ref["id"])).map{it+("snapshot" to RecruitmentDb.jsonMap(it["snapshot"]))}
        val version=input["versionId"]?.let{vid->rows.firstOrNull{it["id"].toString()==vid.toString()}?:JobRules.fail("版本不存在",404)}?:rows.firstOrNull{it["id"].toString()==ref["currentVersionId"].toString()}
        if(candidate){if(version==null)return emptyMap()
            val allowed=setOf("id","versionNo","snapshot","state","sentAt","expiresAt","response","responseSource","respondedAt","recordedAt","revokedAt")
            val state=OfferRules.effective(version["state"],version["expiresAt"])
            return mapOf("id" to ref["id"],"applicationRecordId" to app["id"],"revision" to ref["revision"],"applicationRevision" to app["revision"],"currentVersionId" to ref["currentVersionId"],"state" to state,"version" to (version.filterKeys{it in allowed}+("state" to state)),"canRespond" to (state=="sent"&&ref["state"]=="sent"&&app["state"]=="offer_sent"&&version["id"]==ref["currentVersionId"]),"history" to rows.map{it.filterKeys{k->k in setOf("id","versionNo","state","sentAt","expiresAt","response","respondedAt")}})
        }
        val audits=RecruitmentDb.query(db,"select operation,reason,founder_name,found_time,actor_type,metadata::text as metadata from hr_audit where tenant_id=? and application_id=? and entity_type='offer' and entity_id=? order by found_time desc,id desc limit 200",RecruitmentDb.scope+JobRules.positiveId(ref["id"]))
        val notifications=RecruitmentDb.query(db,"select id,offer_version_id,event_type,recipient_id,payload->>'recipientName' as recipient_name,channel,state,error_message,available_at,accepted_at from hr_notification_task where tenant_id=? and application_id=? and offer_id=? order by found_time desc limit 30",RecruitmentDb.scope+JobRules.positiveId(ref["id"]))
        return ref+info(app)+OfferApproval.detail(db,ref,actor)+mapOf("reviewContext" to mapOf("snapshot" to OfferReview.resume(app,assets),"records" to InterviewFlow.records(db,JobRules.positiveId(app["id"]))),"draftData" to RecruitmentDb.jsonMap(ref["draftData"]),"draftHtml" to OfferDocument.html(OfferDocument.read(RecruitmentDb.jsonMap(ref["draftData"])["documentJson"],RecruitmentDb.jsonMap(ref["draftData"])["body"]?.toString().orEmpty())),"applicationRevision" to app["revision"],"applicationState" to app["state"],"draftAttachments" to attachments(db,ref,RecruitmentDb.jsonMap(ref["draftData"])["attachmentIds"]),"versions" to rows.map{row->row+("proofs" to attachments(db,ref,RecruitmentDb.json.readValue(row["proofAssetIds"].toString(),List::class.java),true))},"version" to version,"events" to audits,"notifications" to notifications,"state" to if(ref["state"]=="sent")OfferRules.effective(ref["state"],version?.get("expiresAt"))else ref["state"])
    }
    fun interviewRecord(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> = OfferReview.record(input,actor,assets)
    fun resumeDownload(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","assetId"))
        return assets.downloadTicket(JobRules.positiveId(input["assetId"]),actor,JobRules.positiveId(input["id"]))
    }
    fun applications(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("keyword","page","pageSize"));HrAccess.requireEmployee(actor)
        val size=JobRules.integer(input["pageSize"]?:10,"每页条数",1,100);val page=JobRules.integer(input["page"]?:1,"页码",1,10000)
        val clauses=mutableListOf("a.tenant_id=?","a.application_id=?","a.archived=false","a.state in ('interview_passed','decision_pending','offer_pending')","r.conclusion='pass'","r.round_no=a.current_round_no","not exists(select 1 from hr_offer o where o.application_record_id=a.id)","not exists(select 1 from hr_appointment p where p.application_record_id=a.id and p.state in ('confirmed','proposed'))","not exists(select 1 from hr_schedule_proposal p where p.application_record_id=a.id and p.state in ('awaiting_interviewer','awaiting_candidate') and p.expires_at>(current_timestamp at time zone 'UTC'))")
        val values=RecruitmentDb.scope.toMutableList<Any?>();HrAccess.jobIds(actor,setOf(HrAccess.RECRUITER))?.let{ids->clauses+="a.job_id in (${ids.ifEmpty{listOf(-1L)}.joinToString{"?"}})";values.addAll(ids.ifEmpty{listOf(-1L)})}
        val word=RecruitmentRules.text(input,"keyword",120);if(word.isNotBlank()){clauses+="(a.snapshot->'profile'->>'name' ilike ? or a.snapshot->'job'->>'title' ilike ?)";values.addAll(listOf("%$word%","%$word%"))}
        val from="from hr_application a join hr_interview_result r on r.id=a.latest_interview_result_id and r.application_record_id=a.id where ${clauses.joinToString(" and ")}"
        val total=RecruitmentDb.query("select count(*) as total $from",values).first()["total"]
        val rows=RecruitmentDb.query("select a.id,a.revision,a.snapshot->'profile'->>'name' as candidate_name,a.snapshot->'job'->>'title' as job_title $from order by a.update_time desc limit ? offset ?",values+listOf(size,(page-1)*size))
        return mapOf("rows" to rows,"total" to total)
    }
    fun options(actor:RecruitmentDb.Actor):Map<String,Any?> {
        HrAccess.requireEmployee(actor)
        val ids=HrAccess.jobIds(actor,OfferApprovalRules.readers);val filters=if(ids==null)""else" and id in (${ids.ifEmpty{listOf(-1L)}.joinToString{"?"}})"
        return mapOf("owners" to RecruitmentDb.query("select distinct owner_id as id,owner_name as name from hr_offer where tenant_id=? and application_id=?"+(if(ids==null)""else" and job_id in (${ids.ifEmpty{listOf(-1L)}.joinToString{"?"}})")+" order by owner_name limit 500",RecruitmentDb.scope+(ids?.ifEmpty{listOf(-1L)}?:emptyList())),"jobs" to RecruitmentDb.query("select id,title from hr_job where tenant_id=? and application_id=?$filters order by title limit 500",RecruitmentDb.scope+(ids?.ifEmpty{listOf(-1L)}?:emptyList())),"templates" to RecruitmentDb.query("select t.id,t.name,t.is_default,v.id as version_id,v.content,v.document_json::text as document_json,v.content_format from hr_offer_template t join hr_offer_template_version v on v.id=t.current_version_id where t.tenant_id=? and t.application_id=? and t.status='enabled' order by t.is_default desc,t.name limit 200",RecruitmentDb.scope).map{it+mapOf("documentJson" to it["documentJson"]?.let{raw->RecruitmentDb.jsonMap(raw)},"documentHtml" to it["documentJson"]?.let{raw->OfferDocument.html(OfferDocument.read(RecruitmentDb.jsonMap(raw)))})},"variables" to OfferRules.variables,"canTemplates" to HrAccess.hasButton(actor,"offerList","templates"))
    }
    fun templateDetail(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id"));HrAccess.requireEmployee(actor)
        val db=RecruitmentDb.db();val template=RecruitmentDb.row(db,"hr_offer_template",JobRules.positiveId(input["id"]),"id,name,status,revision,is_default,current_version_id")
        return template+mapOf("versions" to RecruitmentDb.query(db,"select id,version_no,content,document_json::text as document_json,content_format,found_time from hr_offer_template_version where tenant_id=? and application_id=? and template_id=? order by version_no desc",RecruitmentDb.scope+JobRules.positiveId(template["id"])).map{it+mapOf("documentJson" to it["documentJson"]?.let{raw->RecruitmentDb.jsonMap(raw)},"documentHtml" to it["documentJson"]?.let{raw->OfferDocument.html(OfferDocument.read(RecruitmentDb.jsonMap(raw)))})},"variables" to OfferRules.variables)
    }
    fun saveTemplate(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","name","content","documentJson","contentFormat"));HrAccess.requireEmployee(actor)
        val name=RecruitmentRules.text(input,"name",120,true);val document=input["documentJson"]?.let{OfferDocument.read(it)};val content=document?.let{OfferDocument.text(it)}?:RecruitmentRules.text(input,"content",30000,true);val variables=OfferRules.template(content)
        return RecruitmentDb.tx { db->val old=input["id"]?.let{RecruitmentDb.row(db,"hr_offer_template",JobRules.positiveId(it),"id,revision",true)};if(old!=null)RecruitmentRules.checkRevision(old,input)
            val id=old?.let{JobRules.positiveId(it["id"])}?:RecruitmentDb.insert(db,"hr_offer_template",mapOf("name" to name,"status" to "enabled","revision" to 1,"isDefault" to false),actor)
            val n=RecruitmentDb.query(db,"select coalesce(max(version_no),0)+1 as n from hr_offer_template_version where tenant_id=? and application_id=? and template_id=?",RecruitmentDb.scope+id).first()["n"].toString().toInt()
            val vid=RecruitmentDb.insert(db,"hr_offer_template_version",mapOf("templateId" to id,"versionNo" to n,"content" to content,"documentJson" to document?.let{RecruitmentDb.encode(it)},"contentFormat" to if(document==null)"plain"else OfferDocument.FORMAT,"variables" to RecruitmentDb.encode(variables)),actor)
            RecruitmentDb.update(db,"hr_offer_template",id,mapOf("name" to name,"currentVersionId" to vid,"revision" to if(old==null)1 else old["revision"].toString().toInt()+1),actor)
            mapOf("id" to id.toString())
        }
    }
    fun setTemplateStatus(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","status","isDefault"));HrAccess.requireEmployee(actor)
        if(input["status"] !in setOf("enabled","disabled")||input["isDefault"] !is Boolean)JobRules.fail("模板状态无效",400)
        return RecruitmentDb.tx{db->
            // Serialize default switching before taking any template row lock.
            RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext('hr-offer-template-default'))")
            val t=RecruitmentDb.row(db,"hr_offer_template",JobRules.positiveId(input["id"]),"id,revision",true);RecruitmentRules.checkRevision(t,input)
            val default=input["isDefault"]==true&&input["status"]=="enabled"
            if(default)RecruitmentDb.updateWhere(db,"hr_offer_template",mapOf("isDefault" to false),"is_default=true",emptyList(),actor,true)
            RecruitmentDb.update(db,"hr_offer_template",JobRules.positiveId(t["id"]),mapOf("status" to input["status"],"isDefault" to default,"revision" to t["revision"].toString().toInt()+1),actor);mapOf("ok" to true)
        }
    }
    fun prepareAttachment(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","fileName","size","proof"))
        return RecruitmentDb.tx{db->val (_,offer)=locked(db,JobRules.positiveId(input["id"]),actor,setOf(HrAccess.RECRUITER));val proof=input["proof"]==true
            if(!proof)OfferApproval.editable(db,offer,actor)
            if(proof&&offer["state"]!="sent"||!proof&&offer["state"]!="draft")JobRules.fail("当前状态不能上传此用途的附件",409)
            assets.offerUploadTicket(db,offer,input,actor,proof)
        }
    }
    fun download(input:Map<String,Any?>,actor:RecruitmentDb.Actor,candidate:Boolean=false):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","versionId","assetId"))
        val db=RecruitmentDb.db();val offer=RecruitmentDb.row(db,"hr_offer",JobRules.positiveId(input["id"]),COLS);val app=OfferApproval.application(db,JobRules.positiveId(offer["applicationRecordId"]),actor)
        if(!candidate)HrAccess.requireEmployee(actor)
        val aid=JobRules.positiveId(input["assetId"])
        val version=input["versionId"]?.let{RecruitmentDb.row(db,"hr_offer_version",JobRules.positiveId(it),VCOLS)}
        if(version!=null&&version["offerId"].toString()!=offer["id"].toString())JobRules.fail("版本归属无效",403)
        val snapshot=RecruitmentDb.jsonMap(version?.get("snapshot")?:offer["draftData"])
        val visible=attachmentIds(snapshot["attachmentIds"])
        val proofs=if(version==null)emptyList()else RecruitmentDb.json.readValue(version["proofAssetIds"].toString(),List::class.java).map{JobRules.positiveId(it)}
        if(aid !in visible&&(!candidate&&aid in proofs).not()||candidate&&version==null)JobRules.fail("无权读取此 Offer 附件",403)
        return assets.downloadTicket(aid,actor)
    }
}
