package com.zz.platform.sd.hr.offer

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService

/** Offer-only access: new approval roles do not gain access to other recruitment modules. */
object OfferApproval {
    const val COLS="id,offer_id,round_no,initiator_id,initiator_name,source_revision,role_chain::text as role_chain,current_node,status,content_hash,submitted_at,completed_at"
    fun grants(db:AnylineService<*>,actor:RecruitmentDb.Actor,job:Long):Set<String> = if(!HrAccess.member(actor))emptySet()else OfferApprovalRules.readers.filter{HrAccess.platformRole(actor,it)}.toSet()
    fun requireRole(db:AnylineService<*>,actor:RecruitmentDb.Actor,job:Long,role:String) {
        if(role !in grants(db,actor,job))JobRules.fail("缺少${OfferApprovalRules.roleLabels[role]}角色",403)
    }
    fun application(db:AnylineService<*>,id:Long,actor:RecruitmentDb.Actor,lock:Boolean=false,roles:Set<String> = OfferApprovalRules.readers):Map<String,Any?> {
        val app=RecruitmentDb.row(db,"hr_application",id,ApplicationService.APP_COLUMNS,lock)
        if(app["archived"]==true)JobRules.fail("投递记录不存在",404)
        when(actor.type){
            "employee"->HrAccess.requireEmployee(actor)
            "candidate"->if(app["candidateId"].toString()!=actor.id.toString())JobRules.fail("无权访问此Offer",403)
            else->JobRules.fail("身份无效",403)
        }
        return app
    }
    fun current(db:AnylineService<*>,offer:Map<String,Any?>,lock:Boolean=false):Map<String,Any?>? = offer["approvalRoundId"]?.let{
        val round=RecruitmentDb.row(db,"hr_offer_approval_round",JobRules.positiveId(it),COLS,lock)
        if(round["offerId"].toString()!=offer["id"].toString())JobRules.fail("审批轮次归属无效",409)
        round
    }
    fun editable(db:AnylineService<*>,offer:Map<String,Any?>,actor:RecruitmentDb.Actor) {
        val round=current(db,offer,true)?:return
        if(round["status"]=="pending")JobRules.fail("审批进行中，不能修改内容或附件",409)
        if(round["status"] in setOf("returned","rejected")&&round["initiatorId"].toString()!=actor.id.toString())JobRules.fail("请由本轮发起人修改并重新提交",403)
    }
    fun close(db:AnylineService<*>,offer:Map<String,Any?>,status:String,actor:RecruitmentDb.Actor) {
        val round=current(db,offer,true)?:return
        if(round["status"]!="pending"&&!(status=="invalidated"&&round["status"]=="approved"))return
        RecruitmentDb.update(db,"hr_offer_approval_round",JobRules.positiveId(round["id"]),mapOf("status" to status,"completedAt" to RecruitmentDb.now()),actor)
        event(db,offer,round,status,"",actor,null)
    }
    fun events(db:AnylineService<*>,offer:Map<String,Any?>):List<Map<String,Any?>> = RecruitmentDb.query(db,"select id,operation,reason,founder,founder_name,found_time,metadata::text as metadata from hr_audit where tenant_id=? and application_id=? and entity_type='offer_approval' and entity_id=? order by found_time,id",RecruitmentDb.scope+JobRules.positiveId(offer["id"])).map{it+("metadata" to RecruitmentDb.jsonMap(it["metadata"]))}
    fun event(db:AnylineService<*>,offer:Map<String,Any?>,round:Map<String,Any?>,action:String,reason:String,actor:RecruitmentDb.Actor,target:Int?,recipient:OfferApprovalRules.Recipient?=null) {
        val metadata=mapOf("roundId" to round["id"],"roundNo" to round["roundNo"],"fromNode" to round["currentNode"],"toNode" to target,"roleChain" to OfferApprovalRules.chain(round["roleChain"]))+
            if(recipient==null)emptyMap()else mapOf("targetEmployeeId" to recipient.id.toString(),"targetEmployeeName" to recipient.name)
        val eventId=RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "offer_approval","entityId" to JobRules.positiveId(offer["id"]),"operation" to action,"reason" to reason,"metadata" to RecruitmentDb.encode(metadata)),actor)
        OfferApprovalNotifications.enqueue(db,JobRules.positiveId(offer["id"]),JobRules.positiveId(round["id"]),eventId,action,recipient,actor)
    }
    fun members(db:AnylineService<*>,job:Long,role:String,person:Long?=null):List<Map<String,Any?>> = HrAccess.members(db,job,role,person)
    fun detail(db:AnylineService<*>,offer:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        val job=JobRules.positiveId(offer["jobId"]);val granted=grants(db,actor,job);val round=current(db,offer)
        val events=events(db,offer);val assignment=OfferApprovalRules.assignment(round,events)
        val chain=round?.let{OfferApprovalRules.chain(it["roleChain"])}.orEmpty()
        val node=round?.get("currentNode")?.toString()?.toInt()?:0
        val pending=round?.get("status")=="pending"
        val currentRole=if(pending)chain.getOrNull(node)else null
        val edit=offer["state"]=="draft"&&HrAccess.RECRUITER in granted&&!pending&&(round?.get("status") !in setOf("returned","rejected")||round?.get("initiatorId").toString()==actor.id.toString())
        val members=if(currentRole==null||assignment.personal&&assignment.recipient==null)emptyList()else members(db,job,currentRole,if(assignment.personal)assignment.recipient?.id else null)
        val actions=mutableListOf<String>()
        if(edit)actions.addAll(listOf("save","prepareAttachment"))
        if(edit&&!(round?.get("status")=="approved"&&offer["approvedRevision"].toString()==offer["revision"].toString()))actions+="submitApproval"
        if(OfferApprovalRules.canApprove(offer,round,events,actor.id,granted))actions.addAll(listOf("approve","returnApproval","rejectApproval"))
        if(offer["state"]=="draft"&&round?.get("status")=="approved"&&offer["approvedRevision"].toString()==offer["revision"].toString()&&HrAccess.RECRUITER in granted)actions+="send"
        val rounds=RecruitmentDb.query(db,"select $COLS from hr_offer_approval_round where tenant_id=? and application_id=? and offer_id=? order by round_no desc",RecruitmentDb.scope+JobRules.positiveId(offer["id"])).map{it+("roleChain" to OfferApprovalRules.chain(it["roleChain"]))}
        return mapOf("approval" to ((round?:mapOf("status" to "unsubmitted"))+mapOf("roleChain" to chain,"currentRole" to currentRole,"currentRoleLabel" to OfferApprovalRules.roleLabels[currentRole],"members" to members,"nodeMembers" to chain.associateWith{role->if(role==currentRole)members else members(db,job,role)},"missingMembers" to (pending&&members.isEmpty()),"personalAssignment" to assignment.personal,"assignedEmployee" to assignment.recipient?.data())),"allowedActions" to actions,"approvalRounds" to rounds,"approvalEvents" to events)
    }
    /** Add only the action flag; batch current-page evidence instead of loading each Offer detail. */
    fun listRows(rows:List<Map<String,Any?>>,actor:RecruitmentDb.Actor):List<Map<String,Any?>> {
        if(rows.isEmpty())return rows
        val db=RecruitmentDb.db()
        val root=HrAccess.root(actor)
        val grants=grants(db,actor,0).map{mapOf("roleId" to it,"jobId" to 0L)}
        val ids=rows.mapNotNull{it["id"]?.toString()?.toLongOrNull()?.takeIf{id->id>0}}.distinct()
        if((!root&&grants.isEmpty())||ids.isEmpty())return rows.map{it+("canApprove" to false)}
        val rounds=RecruitmentDb.query(db,"select o.id as offer_id,o.job_id,o.state as offer_state,r.id,r.role_chain::text as role_chain,r.current_node,r.status,r.initiator_id,r.initiator_name from hr_offer o join hr_offer_approval_round r on r.id=o.approval_round_id and r.offer_id=o.id and r.tenant_id=o.tenant_id and r.application_id=o.application_id join hr_application a on a.id=o.application_record_id and a.tenant_id=o.tenant_id and a.application_id=o.application_id where o.tenant_id=? and o.application_id=? and o.id in (${ids.joinToString{"?"}}) and o.state='draft' and r.status='pending' and a.archived=false",RecruitmentDb.scope+ids)
        if(rounds.isEmpty())return rows.map{it+("canApprove" to false)}
        val roundIds=rounds.map{it["id"].toString()}
        val history=RecruitmentDb.query(db,"select id,entity_id,operation,founder,founder_name,metadata::text as metadata from hr_audit where tenant_id=? and application_id=? and entity_type='offer_approval' and metadata->>'roundId' in (${roundIds.joinToString{"?"}}) order by found_time,id",RecruitmentDb.scope+roundIds).map{it+("metadata" to RecruitmentDb.jsonMap(it["metadata"]))}.groupBy{it["entityId"].toString()}
        val canApprove=rounds.associate{round->
            val allowed=grants.filter{it["jobId"].toString() in setOf("0",round["jobId"].toString())}.map{it["roleId"].toString()}.toSet()
            val id=round["offerId"].toString()
            // Root can open every pending approval; processing still requires the actual business role.
            id to (root||OfferApprovalRules.canApprove(mapOf("state" to round["offerState"]),round,history[id].orEmpty(),actor.id,allowed))
        }
        return rows.map{it+("canApprove" to (canApprove[it["id"].toString()]==true))}
    }
}
