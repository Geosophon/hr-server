package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.offer.OfferApprovalRules as Rules
import com.zz.platform.sd.hr.security.HrAccess as Access
import kotlin.test.*

class OfferApprovalRulesTest {
    @Test fun `list and detail use the same current-node assignment gate`() {
        val offer=mapOf<String,Any?>("state" to "draft")
        val round=mapOf<String,Any?>("id" to "9","status" to "pending","currentNode" to 0,"roleChain" to "[\"hr_approver\",\"hr_manager\",\"hr_general_manager\"]")
        fun event(op:String,person:String,from:Int,to:Int?,extra:Map<String,Any?> = emptyMap())=mapOf<String,Any?>("operation" to op,"founder" to person,"founderName" to "合成员工","metadata" to (mapOf("roundId" to "9","fromNode" to from,"toNode" to to)+extra))
        val submitted=listOf(event("submitApproval","11",0,0))
        assertTrue(Rules.canApprove(offer,round,submitted,21,setOf(Access.APPROVER)))
        assertFalse(Rules.canApprove(offer,round,submitted,31,setOf(Access.HR_MANAGER)))
        assertFalse(Rules.canApprove(offer,round,submitted,21,emptySet()),"A role removed from the effective job grants must hide the action")
        val returned=submitted+event("approve","21",0,1)+event("returnApproval","31",1,0)
        assertTrue(Rules.canApprove(offer,round,returned,21,setOf(Access.APPROVER)))
        assertFalse(Rules.canApprove(offer,round,returned,22,setOf(Access.APPROVER)),"Same role cannot replace the original handler")
        assertFalse(Rules.canApprove(offer,round,returned,31,setOf(Access.APPROVER,Access.HR_MANAGER)),"The returning manager cannot handle the returned step")
        assertFalse(Rules.canApprove(offer,round,listOf(event("returnApproval","31",1,0)),21,setOf(Access.APPROVER)),"Missing original-handler evidence fails closed")
        for(status in listOf("unsubmitted","approved","returned","rejected","cancelled","invalidated"))assertFalse(Rules.canApprove(offer,round+("status" to status),submitted,21,setOf(Access.APPROVER)))
        assertFalse(Rules.canApprove(mapOf("state" to "sent"),round,submitted,21,setOf(Access.APPROVER)))
        assertFalse(Rules.canApprove(offer,null,submitted,21,setOf(Access.APPROVER)))
        assertFalse(Rules.canApprove(offer,round+("currentNode" to 99),submitted,21,setOf(Access.APPROVER)))
    }
    @Test fun `initiator roles choose three two or one remaining nodes without a general manager exemption`() {
        assertEquals(Rules.roles,Rules.chain(setOf(Access.RECRUITER)))
        assertEquals(Rules.roles.drop(1),Rules.chain(setOf(Access.RECRUITER,Access.APPROVER)))
        assertEquals(Rules.roles.drop(2),Rules.chain(setOf(Access.RECRUITER,Access.APPROVER,Access.HR_MANAGER)))
        assertEquals(Rules.roles,Rules.chain(setOf(Access.RECRUITER,Access.GENERAL_MANAGER)))
        assertEquals(403,assertFailsWith<ZZException>{Rules.chain(setOf(Access.HR_MANAGER))}.code)
    }
    @Test fun `return follows the actual chain and rejection always returns to initiator`() {
        for(offset in 0..2){val chain=Rules.roles.drop(offset)
            for(node in chain.indices){
                assertEquals(if(node==0)"returned"else"pending",Rules.move(chain,node,"returnApproval","补充说明").status)
                assertEquals(if(node==0)0 else node-1,Rules.move(chain,node,"returnApproval","说明").node)
                assertEquals("rejected",Rules.move(chain,node,"rejectApproval","重新填写").status)
                assertEquals(if(node==chain.lastIndex)"approved"else"pending",Rules.move(chain,node,"approve","").status)
                for(action in listOf("returnApproval","rejectApproval"))assertEquals(400,assertFailsWith<ZZException>{Rules.move(chain,node,action," \n ")}.code)
            }
        }
        assertEquals(409,assertFailsWith<ZZException>{Rules.move(Rules.roles,3,"approve","")}.code)
    }
    @Test fun `content hash covers all terms and attachments independently of map key order`() {
        val a=mapOf<String,Any?>("salary" to "10000","body" to "正文","attachmentIds" to listOf("123"),"nested" to mapOf("b" to 2,"a" to 1))
        val b=linkedMapOf<String,Any?>("nested" to mapOf("a" to 1,"b" to 2),"attachmentIds" to listOf("123"),"body" to "正文","salary" to "10000")
        assertEquals(Rules.hash(a),Rules.hash(b))
        assertNotEquals(Rules.hash(a),Rules.hash(a+("salary" to "12000")))
        assertNotEquals(Rules.hash(a),Rules.hash(a+("attachmentIds" to listOf("456"))))
    }
    @Test fun `return targets the last actual handler in the same round including legacy events`() {
        val round=mapOf<String,Any?>("id" to "9","status" to "pending","currentNode" to 0,"initiatorId" to "11","initiatorName" to "发起人")
        fun event(op:String,employee:String,from:Int,to:Int?,roundId:String="9",extra:Map<String,Any?> = emptyMap())=mapOf<String,Any?>("operation" to op,"founder" to employee,"founderName" to "员工$employee","metadata" to (mapOf("roundId" to roundId,"fromNode" to from,"toNode" to to)+extra))
        val first=event("approve","21",0,1)
        val legacy=event("returnApproval","31",1,0)
        assertFalse(Rules.assignment(round,listOf(event("submitApproval","11",0,0))).personal)
        val assigned=Rules.assignment(round,listOf(first,legacy))
        assertTrue(assigned.personal);assertEquals(21L,assigned.recipient?.id)
        assertEquals("员工21",assigned.recipient?.name)
        // Ignore other rounds and use the most recent successful visit, not a stale earlier handler.
        val repeated=listOf(first,legacy,event("approve","21",0,1),event("approve","22",0,1),event("approve","99",0,1,"8"),legacy)
        assertEquals(22L,Rules.assignment(round,repeated).recipient?.id)
        val frozen=event("returnApproval","31",1,0,extra=mapOf("targetEmployeeId" to "21","targetEmployeeName" to "原审批人"))
        assertEquals(Rules.Recipient(21,"原审批人"),Rules.assignment(round,listOf(first,frozen)).recipient)
        assertTrue(Rules.assignment(round,listOf(legacy)).personal)
        assertNull(Rules.assignment(round,listOf(legacy)).recipient)
        assertNull(Rules.previousHandler(round,listOf(event("approve","99",0,1,"8")),0))
        assertNull(Rules.assignment(round,listOf(first,event("returnApproval","31",2,1))).recipient)
        assertTrue(Rules.assignment(round,emptyList()).personal)
        // A successful re-approval returns to normal forward role routing.
        assertFalse(Rules.assignment(round+("currentNode" to 1),listOf(first,legacy,event("approve","21",0,1))).personal)
        for(status in listOf("returned","rejected"))assertEquals(Rules.Recipient(11,"发起人"),Rules.assignment(round+("status" to status),listOf(first)).recipient)
    }
}
