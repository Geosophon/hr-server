package com.zz.platform.sd.hr.offer

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService
import java.net.URI

/** No credentials or user-provided routes are stored in approval messages. */
object OfferApprovalNotificationRules {
    const val PENDING="offer_approval_pending"
    const val RETURNED="offer_approval_returned"
    const val REJECTED="offer_approval_rejected"
    const val APPROVED="offer_approval_approved"
    val events=setOf(PENDING,RETURNED,REJECTED,APPROVED)
    fun dedupeKey(eventId:Long,recipient:Long)="offer-approval:$eventId:$recipient:wecom"
    fun event(action:String,status:String):String? = when(action){
        "submitApproval"->PENDING
        "approve"->if(status=="approved")APPROVED else PENDING
        "returnApproval"->RETURNED
        "rejectApproval"->REJECTED
        else->null
    }
    private fun same(a:Any?,b:Any?)=a!=null&&b!=null&&a.toString()==b.toString()
    fun matches(task:Map<String,Any?>,offer:Map<String,Any?>,round:Map<String,Any?>?,eventId:Any?):Boolean {
        if(task["eventType"] !in events||task["channel"]!="wecom"||task["recipientKind"]!="employee"||offer["state"]!="draft"||round==null)return false
        val p=RecruitmentDb.jsonMap(task["payload"])
        return same(task["offerId"],offer["id"])&&same(task["applicationRecordId"],offer["applicationRecordId"])&&
            same(offer["approvalRoundId"],round["id"])&&same(round["offerId"],offer["id"])&&same(p["roundId"],round["id"])&&
            same(p["offerRevision"],offer["revision"])&&same(p["status"],round["status"])&&same(p["node"],round["currentNode"])&&same(p["eventId"],eventId)
    }
    fun link(entry:String,id:Any?):String {
        val uri=try{URI(entry)}catch(_:Exception){JobRules.fail("Offer通知入口无效",503)}
        if(uri.scheme!="https"||uri.host==null||uri.userInfo!=null||uri.query!=null||uri.rawFragment!="/login/wecom")
            JobRules.fail("请将平台HR应用回调配置为HR管理端的#/login/wecom入口",503)
        val offerId=JobRules.positiveId(id)
        return entry.substringBefore('#')+"#/recruitment/offers?offerId=$offerId"
    }
    fun content(event:Any?):Pair<String,String> = when(event){
            PENDING->"Offer待审批" to "有Offer等待您审批，请查看当前内容及审批记录。"
            RETURNED->"Offer审批已退回" to "Offer已退回给您，请查看退回意见并处理。"
            REJECTED->"Offer审批已驳回" to "您发起的Offer审批已被驳回，请查看意见并修改后重新提交。"
            APPROVED->"Offer审批全部通过" to "您发起的Offer已完成全部审批，请查看并继续发出Offer。"
            else->JobRules.fail("Offer审批通知类型无效",400)
        }
    fun card(task:Map<String,Any?>,entry:String):Map<String,Any?> {
        val (title,text)=content(task["eventType"])
        val payload=RecruitmentDb.jsonMap(task["payload"])
        return mapOf("title" to title,"description" to WecomMessageRules.description(NotificationContent.text(payload,text)),"url" to link(entry,task["offerId"]),"btntxt" to "查看详情")
    }
}

/** Called within the approval transaction; network access belongs to the existing worker. */
object OfferApprovalNotifications {
    fun cancel(db:AnylineService<*>,offerId:Long,actor:RecruitmentDb.Actor) {
        RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "cancelled","leaseUntil" to null),
            "offer_id=? and event_type in (${OfferApprovalNotificationRules.events.joinToString{"?"}}) and state in ('pending','running','blocked','retry_wait','failed')",
            listOf(offerId)+OfferApprovalNotificationRules.events,actor)
    }
    fun enqueue(db:AnylineService<*>,offerId:Long,roundId:Long,eventId:Long,action:String,recipient:OfferApprovalRules.Recipient?,actor:RecruitmentDb.Actor) {
        cancel(db,offerId,actor)
        val round=RecruitmentDb.row(db,"hr_offer_approval_round",roundId,OfferApproval.COLS)
        val event=OfferApprovalNotificationRules.event(action,round["status"].toString())?:return
        val offer=RecruitmentDb.row(db,"hr_offer",offerId,"id,application_record_id,job_id,revision")
        val chain=OfferApprovalRules.chain(round["roleChain"])
        val node=round["currentNode"].toString().toInt()
        val role=if(round["status"]=="pending")chain[node]else HrAccess.RECRUITER
        val people=when {
            recipient!=null->listOf(recipient)
            round["status"]=="approved"->listOfNotNull(OfferApprovalRules.initiator(round))
            else->OfferApproval.members(db,JobRules.positiveId(offer["jobId"]),role).map{OfferApprovalRules.Recipient(JobRules.positiveId(it["id"]),it["name"].toString())}
        }
        val (title,text)=OfferApprovalNotificationRules.content(event)
        for(person in people.distinctBy{it.id})RecruitmentDb.insert(db,"hr_notification_task",mapOf(
            "applicationRecordId" to JobRules.positiveId(offer["applicationRecordId"]),"offerId" to offerId,"eventType" to event,
            "recipientKind" to "employee","recipientId" to person.id,"channel" to "wecom","state" to "pending",
            "dedupeKey" to OfferApprovalNotificationRules.dedupeKey(eventId,person.id),"availableAt" to RecruitmentDb.now(),
            "payload" to RecruitmentDb.encode(mapOf("title" to title,"text" to text,"roundId" to roundId.toString(),"eventId" to eventId.toString(),"offerRevision" to offer["revision"].toString(),
                "status" to round["status"],"node" to node.toString(),"role" to role,"recipientName" to person.name))),actor)
    }
    /** Null means eligible. Re-check on every attempt, including manual retry. */
    fun validate(db:AnylineService<*>,task:Map<String,Any?>):NotificationDelivery.Result? {
        val offer=RecruitmentDb.row(db,"hr_offer",JobRules.positiveId(task["offerId"]),"id,application_record_id,job_id,state,revision,approval_round_id")
        val round=OfferApproval.current(db,offer)?:return NotificationDelivery.Result("cancelled","STALE_OFFER_APPROVAL","Offer已没有当前审批轮次")
        val history=OfferApproval.events(db,offer)
        val last=history.lastOrNull{RecruitmentDb.jsonMap(it["metadata"])["roundId"].toString()==round["id"].toString()}
        if(!OfferApprovalNotificationRules.matches(task,offer,round,last?.get("id")))return NotificationDelivery.Result("cancelled","STALE_OFFER_APPROVAL","Offer审批已流转、修改或结束，旧通知已失效")
        val app=RecruitmentDb.row(db,"hr_application",JobRules.positiveId(offer["applicationRecordId"]),"id,state,archived")
        if(app["archived"]==true||app["state"] in RecruitmentRules.terminal)return NotificationDelivery.Result("cancelled","APPLICATION_ENDED","投递已结束或归档")
        val person=JobRules.positiveId(task["recipientId"])
        val assignment=OfferApprovalRules.assignment(round,history)
        val target=if(round["status"]=="approved")OfferApprovalRules.initiator(round)else assignment.recipient
        if((assignment.personal||round["status"]=="approved")&&target?.id!=person)return NotificationDelivery.Result("cancelled","APPROVAL_RECIPIENT_CHANGED","此通知接收人已不是当前处理人")
        val chain=OfferApprovalRules.chain(round["roleChain"])
        val role=if(round["status"]=="pending")chain[round["currentNode"].toString().toInt()]else HrAccess.RECRUITER
        val actor=RecruitmentDb.Actor(person,"","employee")
        if(role !in OfferApproval.grants(db,actor,JobRules.positiveId(offer["jobId"])))return NotificationDelivery.Result("blocked","APPROVAL_RECIPIENT_UNAUTHORIZED","原接收人当前缺少有效角色，请恢复授权后重试")
        return null
    }
}
