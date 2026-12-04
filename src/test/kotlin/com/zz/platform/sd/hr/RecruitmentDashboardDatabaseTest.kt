package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.RecruitmentDashboard
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.util.ConfigTable
import org.noear.solon.Solon
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class RecruitmentDashboardDatabaseTest {
    @Test fun `summary deduplicates documents and passes and respects scopes and Shanghai boundaries`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--solon.env=test"))
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java))
        try {
            RecruitmentDb.tx { db ->
                // PostgreSQL temporary tables shadow business tables only on this transaction's connection.
                // No persistent business rows or metadata are created, changed or deleted.
                val definitions=mapOf(
                    "hr_job" to "id bigint,tenant_id text,application_id text,status text,archived boolean",
                    "hr_application" to "id bigint,tenant_id text,application_id text,job_id bigint,resume_version_id bigint,state text,archived boolean",
                    "hr_asset" to "id bigint,tenant_id text,application_id text,kind text,status text,found_time timestamp",
                    "hr_resume_version" to "id bigint,tenant_id text,application_id text,asset_id bigint",
                    "hr_offline_resume" to "id bigint,tenant_id text,application_id text,job_id bigint,asset_id bigint,archived boolean",
                    "hr_interview_result" to "id bigint,tenant_id text,application_id text,application_record_id bigint,conclusion text,submitted_at timestamp",
                    "hr_appointment" to "id bigint,tenant_id text,application_id text,application_record_id bigint,round_no int,mode text,start_at timestamp,end_at timestamp,state text"
                )
                definitions.forEach{(table,columns)->RecruitmentDb.execute(db,"create temporary table $table ($columns) on commit drop",emptyList())}
                fun insert(table:String,data:Map<String,Any?>,tenant:String="zz") {
                    check(table in definitions)
                    val row=mapOf("tenant_id" to tenant,"application_id" to "hr")+data
                    RecruitmentDb.execute(db,"insert into $table (${row.keys.joinToString()}) values (${row.keys.joinToString{"?"}})",row.values.toList())
                }
                val now=LocalDateTime.parse("2026-10-13T04:00:00")
                val month=LocalDateTime.parse("2026-09-30T16:00:00")
                val nextMonth=LocalDateTime.parse("2026-10-31T16:00:00")
                val day=LocalDateTime.parse("2026-10-12T16:00:00")
                assertEquals(month,RecruitmentDashboard.monthStart(now))
                assertEquals(day,RecruitmentDashboard.dayStart(now))
                assertEquals(LocalDateTime.parse("2026-10-31T16:00:00"),RecruitmentDashboard.monthStart(nextMonth))
                for(id in listOf(10,20,30,40,50))insert("hr_job",mapOf("id" to id,"status" to if(id==30)"closed"else"published","archived" to (id==40)),if(id==50)"another"else"zz")
                for(id in 101..110)insert("hr_asset",mapOf("id" to id,"kind" to if(id==106)"photo"else"resume","status" to if(id==105)"rejected"else"validated","found_time" to when(id){101->month.minusSeconds(1);102->month;103->nextMonth;else->now}),if(id==109)"another"else"zz")
                val assets=listOf(101,101,102,103,108,107,109,105,106)
                assets.forEachIndexed{index,asset->
                    val tenant=if(asset==109)"another"else"zz"
                    insert("hr_resume_version",mapOf("id" to 201+index,"asset_id" to asset),tenant)
                    insert("hr_application",mapOf("id" to index+1,"job_id" to if(index==3)20 else 10,"resume_version_id" to 201+index,"archived" to (index==5)),tenant)
                }
                val stages=listOf("screening_pending","screening_manual","waiting_interview","interview_confirming","interview_scheduled","interview_active","interview_evaluation","first_review","waiting_second","second_evaluation","hired","screening_pending","screening_pending","interview_passed")
                stages.forEachIndexed{index,state->insert("hr_application",mapOf("id" to 20+index,"job_id" to if(index in setOf(8,9))20 else 10,"state" to state,"archived" to (index==11)),if(index==12)"another"else"zz")}
                for((id,asset) in listOf(301 to 104,302 to 108,303 to 110,304 to 107,305 to null))insert("hr_offline_resume",mapOf("id" to id,"job_id" to if(id==303)20 else 10,"asset_id" to asset,"archived" to (id==304)))
                val results=listOf(
                    Triple(1,"pass",month),Triple(1,"pass",now),Triple(2,"pass",now),
                    Triple(3,"next_round",now),Triple(3,"pass",nextMonth),Triple(4,"pass",month.minusSeconds(1)),
                    Triple(5,"pass",month.minusSeconds(1)),Triple(6,"pass",now),Triple(7,"pass",now)
                )
                results.forEachIndexed{index,result->insert("hr_interview_result",mapOf("id" to 501+index,"application_record_id" to result.first,"conclusion" to result.second,"submitted_at" to result.third),if(result.first==7)"another"else"zz")}
                fun appointment(id:Int,app:Int,state:String,time:LocalDateTime=day) {
                    insert("hr_appointment",mapOf("id" to id,"application_record_id" to app,"round_no" to 3,"mode" to if(id%2==0)"human"else"digital","start_at" to time,"end_at" to time.plusMinutes(30),"state" to state),if(app==7)"another"else"zz")
                }
                appointment(401,1,"confirmed")
                appointment(402,2,"completed",day.plusDays(1).minusSeconds(1))
                appointment(403,3,"no_show")
                appointment(404,1,"cancelled");appointment(405,1,"replaced");appointment(406,1,"expired");appointment(407,1,"proposed")
                appointment(408,1,"confirmed",day.plusDays(1));appointment(409,1,"confirmed",day.minusSeconds(1))
                appointment(410,4,"confirmed");appointment(411,6,"confirmed");appointment(412,7,"confirmed")
                fun number(row:Map<String,Any?>,key:String)=row[key].toString().toLong()
                val all=RecruitmentDashboard.summary(null,null,now,db)
                assertEquals(2L,number(all,"activeJobs"))
                assertEquals(6L,number(all,"receivedResumes"))
                assertEquals(4L,number(all,"receivedThisMonth"))
                assertEquals(2L,number(all,"passedThisMonth"))
                val scoped=RecruitmentDashboard.summary(listOf(10),listOf(10),now,db)
                assertEquals(1L,number(scoped,"activeJobs"))
                assertEquals(4L,number(scoped,"receivedResumes"))
                assertEquals(3L,number(scoped,"receivedThisMonth"))
                assertEquals(2L,number(scoped,"passedThisMonth"))
                val approver=RecruitmentDashboard.summary(listOf(10),emptyList(),now,db)
                assertEquals(3L,number(approver,"receivedResumes"),"Unreviewed offline documents require recruiter scope")
                val none=RecruitmentDashboard.summary(emptyList(),emptyList(),now,db)
                assertTrue(none.values.all{it.toString()=="0"})
                val today=RecruitmentDashboard.today(null,now,db)
                assertEquals(listOf("401","403","410","402"),today.map{it["id"]})
                assertEquals(3,today.first()["roundNo"])
                assertEquals(3,RecruitmentDashboard.today(listOf(10),now,db).size)
                assertTrue(RecruitmentDashboard.today(emptyList(),now,db).isEmpty())
                val todo=RecruitmentDashboard.todos(null,db)
                assertEquals(2L,number(todo,"pendingScreening"))
                assertEquals(3L,number(todo,"pendingScheduling"))
                assertEquals(2L,number(todo,"pendingInterview"))
                assertEquals(3L,number(todo,"pendingEvaluation"))
                assertEquals("0",todo["pendingOffer"].toString(),"No pending Offer exists in this synthetic cohort")
                val scopedTodo=RecruitmentDashboard.todos(listOf(10),db)
                for(key in listOf("pendingScreening","pendingScheduling","pendingInterview","pendingEvaluation"))assertEquals(2L,number(scopedTodo,key))
                assertTrue(RecruitmentDashboard.todos(emptyList(),db).filterKeys{it!="pendingOffer"}.values.all{it.toString()=="0"})
            }
        } finally {
            try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}
        }
    }
}
