package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import java.util.UUID

/** Exact synthetic employee IDs only; never assigns a role to a real employee. */
class OfferApprovalTestStaff:AutoCloseable {
    private val ids=mutableListOf<Long>()
    fun employee(vararg roles:String,job:Long=0):RecruitmentDb.Actor {
        val id=RecruitmentDb.id();ids+=id
        val actor=RecruitmentDb.Actor(id,"Offer审批合成员工${ids.size}（非真人）","employee")
        val db=getSysDb();val now=RecruitmentDb.now()
        RecruitmentDb.execute(db,"insert into zz_user(id,code,name,status,founder,founder_name,found_time,updater,updater_name,update_time) values(?,?,?,1,0,?,?,0,?,?)",listOf(id,"offer_it_"+UUID.randomUUID().toString().take(12),actor.name,"合成测试",now,"合成测试",now))
        RecruitmentDb.execute(db,"insert into zz_tenant_application_user(id,user_id,tenant_id,application_id) values(?,?,?,?)",listOf(RecruitmentDb.id(),id)+RecruitmentDb.scope)
        for(role in roles){
            RecruitmentDb.execute(db,"insert into zz_user_role(id,user_id,tenant_id,application_id,role_id) values(?,?,?,?,?)",listOf(RecruitmentDb.id(),id)+RecruitmentDb.scope+role)
            RecruitmentDb.tx{business->RecruitmentDb.insert(business,"hr_employee_scope",mapOf("employeeId" to id,"roleId" to role,"jobId" to job,"enabled" to true,"revision" to 1),RecruitmentDb.system)}
        }
        return actor
    }
    fun owns(id:Any?):Boolean = id?.toString() in ids.map{it.toString()}
    override fun close(){
        val db=getSysDb()
        for(id in ids){
            RecruitmentDb.execute("delete from hr_employee_scope where employee_id=?",listOf(id))
            RecruitmentDb.execute(db,"delete from zz_user_role where user_id=?",listOf(id))
            RecruitmentDb.execute(db,"delete from zz_tenant_application_user where user_id=?",listOf(id))
            RecruitmentDb.execute(db,"delete from zz_user where id=?",listOf(id))
        }
        check(RecruitmentDb.query(db,"select id from zz_user where id in (${ids.ifEmpty{listOf(-1)}.joinToString{"?"}})",ids.ifEmpty{listOf(-1)}).isEmpty())
    }
}
