package com.zz.platform.sd.hr.offer

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.security.HrAccess
import java.security.MessageDigest

object OfferApprovalRules {
    val roles=listOf(HrAccess.APPROVER,HrAccess.HR_MANAGER,HrAccess.GENERAL_MANAGER)
    val readers=(roles+HrAccess.RECRUITER).toSet()
    val roleLabels=mapOf(HrAccess.RECRUITER to "HR招聘",HrAccess.APPROVER to "录用审批人",HrAccess.HR_MANAGER to "HR负责人",HrAccess.GENERAL_MANAGER to "总经理")
    val statusLabels=mapOf("unsubmitted" to "未提交审批","pending" to "审批中","returned" to "退回发起人","rejected" to "驳回发起人","approved" to "审批通过","invalidated" to "审批已失效","cancelled" to "审批已取消")
    fun chain(granted:Set<String>):List<String> {
        if(HrAccess.RECRUITER !in granted)JobRules.fail("仅HR招聘角色可发起审批",403)
        return when {HrAccess.HR_MANAGER in granted->roles.drop(2);HrAccess.APPROVER in granted->roles.drop(1);else->roles}
    }
    fun chain(value:Any?):List<String> {
        val result=RecruitmentDb.json.readValue(value.toString(),List::class.java).map{it.toString()}
        if(result.isEmpty()||result !in (0..2).map{roles.drop(it)})JobRules.fail("审批链无效",409)
        return result
    }
    data class Target(val status:String,val node:Int)
    fun move(chain:List<String>,node:Int,action:String,reason:String):Target {
        if(node !in chain.indices)JobRules.fail("审批节点无效",409)
        if(action in setOf("returnApproval","rejectApproval")&&reason.isBlank())JobRules.fail("退回和驳回必须填写意见",400)
        return when(action){
            "approve"->if(node==chain.lastIndex)Target("approved",node)else Target("pending",node+1)
            "returnApproval"->if(node==0)Target("returned",0)else Target("pending",node-1)
            "rejectApproval"->Target("rejected",0)
            else->JobRules.fail("审批动作无效",400)
        }
    }
    data class Recipient(val id:Long,val name:String) {
        fun data():Map<String,Any?> = mapOf("id" to id.toString(),"name" to name)
    }
    data class Assignment(val personal:Boolean=false,val recipient:Recipient?=null)
    fun canApprove(offer:Map<String,Any?>,round:Map<String,Any?>?,events:List<Map<String,Any?>>,actorId:Long,granted:Set<String>):Boolean {
        if(offer["state"]!="draft"||round?.get("status")!="pending")return false
        val chain=runCatching{chain(round["roleChain"])}.getOrNull()?:return false
        val node=round["currentNode"]?.toString()?.toIntOrNull()?:return false
        if(chain.getOrNull(node) !in granted)return false
        val target=assignment(round,events)
        return !target.personal||target.recipient?.id==actorId
    }
    private fun recipient(id:Any?,name:Any?):Recipient? = id?.toString()?.toLongOrNull()?.takeIf{it>0}?.let{Recipient(it,name?.toString().orEmpty())}
    private fun roundEvents(round:Map<String,Any?>,events:List<Map<String,Any?>>) = events.filter{RecruitmentDb.jsonMap(it["metadata"])["roundId"].toString()==round["id"].toString()}
    /** Events are in audit order. Only an actual approve in this round identifies the previous handler. */
    fun previousHandler(round:Map<String,Any?>,events:List<Map<String,Any?>>,node:Int):Recipient? = roundEvents(round,events).asReversed().firstOrNull{
        it["operation"]=="approve"&&RecruitmentDb.jsonMap(it["metadata"])["fromNode"].toString()==node.toString()
    }?.let{recipient(it["founder"],it["founderName"])}
    fun initiator(round:Map<String,Any?>):Recipient? = recipient(round["initiatorId"],round["initiatorName"])
    fun assignment(round:Map<String,Any?>?,events:List<Map<String,Any?>>):Assignment {
        if(round==null)return Assignment()
        if(round["status"] in setOf("returned","rejected"))return Assignment(true,initiator(round))
        if(round["status"]!="pending")return Assignment()
        val history=roundEvents(round,events);val last=history.lastOrNull()?:return Assignment(true)
        if(last["operation"]!="returnApproval")return Assignment()
        val meta=RecruitmentDb.jsonMap(last["metadata"])
        if(meta["toNode"].toString()!=round["currentNode"].toString())return Assignment(true)
        // New events freeze the recipient; existing rounds derive it from history before this return.
        val person=if(meta.containsKey("targetEmployeeId"))recipient(meta["targetEmployeeId"],meta["targetEmployeeName"])
            else previousHandler(round,history.dropLast(1),round["currentNode"].toString().toInt())
        return Assignment(true,person)
    }
    private fun canonical(value:Any?):Any?=when(value){
        is Map<*,*>->value.entries.associate{it.key.toString() to canonical(it.value)}.toSortedMap()
        is List<*>->value.map{canonical(it)}
        else->value
    }
    fun hash(value:Map<String,Any?>):String=MessageDigest.getInstance("SHA-256").digest(RecruitmentDb.encode(canonical(value)).toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it)}
}
