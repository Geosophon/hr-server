package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.interviewer.InterviewerTasks
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class InterviewerDashboardDatabaseTest {
    @Test fun `personal counts include only assigned active tasks and Shanghai today`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38085","--dubbo.protocol.port=22226","--hr.worker.enabled=false","--solon.env=test"))
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java))
        try {
            RecruitmentDb.tx { db ->
                val definitions=mapOf(
                    "hr_interview_task_schedule" to "id bigint,application_record_id bigint,record_kind text,round_no int,mode text,state text,revision int,start_at timestamp,end_at timestamp,meeting_state text,meeting_mode text,update_time timestamp,candidate_id bigint",
                    "hr_application" to "id bigint,archived boolean,snapshot jsonb",
                    "hr_candidate" to "id bigint,name text",
                    "hr_schedule_proposal" to "id bigint,interviewer_id bigint,expires_at timestamp,staff_confirmed_at timestamp,confirmation_details jsonb",
                    "hr_interviewer" to "id bigint,employee_id bigint,enabled boolean",
                    "hr_evaluation" to "id bigint,appointment_id bigint,employee_id bigint,state text,score numeric",
                    "hr_appointment_participant" to "id bigint,appointment_id bigint,kind text,participant_id bigint,assignment_state text default 'active'",
                    "hr_interview_participant_invitation" to "id bigint,appointment_id bigint,kind text,sender_id bigint,recipient_id bigint,state text,expires_at timestamp",
                    "hr_appointment" to "id bigint,state text,revision int,evaluation_frozen_at timestamp",
                    "hr_notification_task" to "id bigint,appointment_id bigint,appointment_revision int,event_type text,state text"
                )
                definitions.forEach{(table,columns)->RecruitmentDb.execute(db,"create temporary table $table (tenant_id text,application_id text,$columns) on commit drop",emptyList())}
                fun insert(table:String,data:Map<String,Any?>,tenant:String="zz") {
                    val row=mapOf("tenant_id" to tenant,"application_id" to "hr")+data
                    RecruitmentDb.execute(db,"insert into $table (${row.keys.joinToString()}) values (${row.keys.joinToString{"?"}})",row.values.toList())
                }
                val now=LocalDateTime.parse("2026-10-19T04:00:00")
                val day=LocalDateTime.parse("2026-10-18T16:00:00")
                for(tenant in listOf("zz","other")) {
                    insert("hr_application",mapOf("id" to 1,"archived" to false),tenant)
                    insert("hr_candidate",mapOf("id" to 1,"name" to "合成候选人"),tenant)
                    insert("hr_interviewer",mapOf("id" to 1,"employee_id" to 7,"enabled" to true),tenant)
                }
                insert("hr_application",mapOf("id" to 2,"archived" to true))
                fun task(id:Int,state:String,proposal:Boolean=false,employee:Int=7,tenant:String="zz",app:Int=1,time:LocalDateTime=day,expires:LocalDateTime=RecruitmentDb.now().plusDays(1)) {
                    insert("hr_interview_task_schedule",mapOf("id" to id,"application_record_id" to app,"record_kind" to if(proposal)"proposal"else"appointment","candidate_id" to 1,"round_no" to 2,"mode" to "human","state" to state,"start_at" to time),tenant)
                    if(proposal)insert("hr_schedule_proposal",mapOf("id" to id,"interviewer_id" to 1,"expires_at" to expires),tenant)
                    else {
                        insert("hr_appointment",mapOf("id" to id,"state" to state,"revision" to 3),tenant)
                        insert("hr_appointment_participant",mapOf("id" to id,"appointment_id" to id,"kind" to "employee","participant_id" to employee),tenant)
                    }
                }
                task(1,"awaiting_interviewer",true);task(2,"awaiting_candidate",true)
                task(3,"awaiting_interviewer",true,expires=now)
                task(4,"confirmed");task(5,"completed");task(6,"completed")
                insert("hr_evaluation",mapOf("id" to 1,"appointment_id" to 6,"employee_id" to 7,"state" to "submitted"))
                task(7,"confirmed",employee=8);task(8,"confirmed",tenant="other");task(9,"confirmed",app=2)
                task(10,"cancelled");task(11,"confirmed",time=day.plusDays(1));task(12,"no_show",time=day.minusSeconds(1))
                // Multiple participant rows must not multiply the workbench count.
                insert("hr_appointment_participant",mapOf("id" to 99,"appointment_id" to 4,"kind" to "employee","participant_id" to 7))
                task(13,"awaiting_candidate",true,expires=now)
                val phases=RecruitmentDb.query(db,"select id,phase from (${InterviewerTasks.source(7)}) task where id in (3,13)",listOf(now)+RecruitmentDb.scope+listOf(7,7)).associate{it["id"].toString() to it["phase"]}
                assertEquals("interviewer_confirmation_timeout",phases["3"])
                assertEquals("candidate_confirmation_timeout",phases["13"])
                RecruitmentDb.execute(db,"update hr_interview_task_schedule set meeting_state='manual_ready',meeting_mode='offline' where id=4",emptyList())
                val meeting=RecruitmentDb.query(db,"select meeting_state,meeting_mode from (${InterviewerTasks.source(7)}) task where id=4",listOf(now)+RecruitmentDb.scope+listOf(7,7)).single()
                assertEquals("manual_ready",meeting["meetingState"])
                assertEquals("offline",meeting["meetingMode"])
                val dashboard=InterviewerTasks.dashboard(7,now,db)
                val summary=dashboard["personalSummary"] as Map<*,*>
                assertEquals("1",summary["pendingConfirmation"].toString())
                assertEquals("1",summary["awaitingCandidate"].toString())
                assertEquals("2",summary["pendingInterview"].toString())
                assertEquals("1",summary["pendingEvaluation"].toString())
                assertEquals(listOf("4","5","6"),(dashboard["today"] as List<*>).map{(it as Map<*,*>)["id"]})
                val empty=InterviewerTasks.dashboard(999,now,db)["personalSummary"] as Map<*,*>
                assertTrue(empty.values.all{it.toString()=="0"})
                // Task-list visibility is independent of dashboard counts and applies before paging.
                task(14,"replaced");task(15,"cancelled",true)
                task(16,"cancelled",employee=8);task(17,"replaced",tenant="other");task(18,"cancelled",app=2)
                val service=Solon.context().getBean(com.zz.platform.sd.hr.interviewer.ProposalService::class.java)
                val actor=RecruitmentDb.Actor(7,"合成面试官","employee")
                fun tasks(input:Map<String,Any?> = emptyMap()):Pair<List<Int>,Long> {
                    val result=service.tasks(actor,mapOf("pageSize" to 2)+input)
                    val ids=(result["rows"] as List<*>).map{(it as Map<*,*>)["id"].toString().toInt()}
                    return ids to result["total"].toString().toLong()
                }
                assertEquals(listOf(13,12) to 9L,tasks())
                assertEquals(listOf(11,6) to 9L,tasks(mapOf("page" to 2)))
                assertEquals(listOf(15,14) to 12L,tasks(mapOf("showAll" to 1)))
                assertEquals(emptyList<Int>() to 0L,tasks(mapOf("state" to "cancelled")))
                assertEquals(listOf(15,10) to 2L,tasks(mapOf("showAll" to true,"state" to "cancelled")))
                assertEquals(emptyList<Int>() to 0L,tasks(mapOf("state" to "replaced")))
                assertEquals(listOf(14) to 1L,tasks(mapOf("showAll" to 1,"state" to "replaced","keyword" to "合成","roundNo" to 2)))
                assertEquals(emptyList<Int>() to 0L,tasks(mapOf("showAll" to 1,"state" to "replaced","roundNo" to 1)))
                assertTrue(tasks(mapOf("state" to "expired")).second>0,"Timeout tasks remain visible by default")
                assertEquals(listOf(13,12) to 9L,tasks(mapOf("showAll" to 0)))
                assertEquals(listOf(13,12) to 9L,tasks(),"Showing all never leaks into the next default request")
                RecruitmentDb.execute(db,"update hr_interviewer set enabled=false where tenant_id='zz' and application_id='hr' and id=1",emptyList())
                assertEquals(listOf(13,12) to 9L,tasks(),"Disabling future matching must not hide issued tasks")
                assertEquals(summary,InterviewerTasks.dashboard(7,now,db)["personalSummary"])
                fun submitted(id:Int)=RecruitmentDb.query(db,"select arrangement_submitted from (${InterviewerTasks.source(7)}) task where id=?",listOf(now)+RecruitmentDb.scope+listOf(7,7,id)).single()["arrangementSubmitted"]
                assertEquals(false,submitted(4),"Meeting preparation alone is not a dispatch")
                insert("hr_notification_task",mapOf("id" to 1,"appointment_id" to 4,"appointment_revision" to 2,"event_type" to "meeting_ready","state" to "succeeded"))
                assertEquals(false,submitted(4),"The prior arrangement version must not count")
                insert("hr_notification_task",mapOf("id" to 2,"appointment_id" to 4,"appointment_revision" to 3,"event_type" to "meeting_arrangement_sent","state" to "pending"))
                assertEquals(true,submitted(4),"Explicitly submitted sends count while queued")
                insert("hr_notification_task",mapOf("id" to 3,"appointment_id" to 5,"appointment_revision" to 2,"event_type" to "meeting_ready","state" to "cancelled"))
                assertEquals(true,submitted(5),"Completion must preserve the last active arrangement send")
                insert("hr_interview_participant_invitation",mapOf("id" to 500,"appointment_id" to 4,"kind" to "addition","sender_id" to 7,"recipient_id" to 7,"state" to "pending","expires_at" to RecruitmentDb.now().plusDays(1)))
                insert("hr_interview_task_schedule",mapOf("id" to 500,"application_record_id" to 1,"record_kind" to "participant_invitation","candidate_id" to 1,"round_no" to 2,"mode" to "human","state" to "pending","revision" to 99))
                assertEquals(true,submitted(500),"Invitation IDs and revisions must not replace the appointment identity")
                assertEquals(false,submitted(1),"Proposals have no submitted formal arrangement")
                insert("hr_interview_participant_invitation",mapOf("id" to 501,"appointment_id" to 4,"kind" to "addition","sender_id" to 7,"recipient_id" to 7,"state" to "pending","expires_at" to RecruitmentDb.now().minusSeconds(1)))
                insert("hr_interview_task_schedule",mapOf("id" to 501,"application_record_id" to 1,"record_kind" to "participant_invitation","candidate_id" to 1,"round_no" to 2,"mode" to "human","state" to "pending","revision" to 1))
                assertFalse(501 in tasks(mapOf("pageSize" to 100)).first,"Expired invitation is hidden even while its stored state is pending")
                assertTrue(500 in tasks(mapOf("pageSize" to 100)).first,"Live pending invitations remain visible")
                assertEquals(listOf(501,13,3) to 3L,tasks(mapOf("showAll" to 1,"state" to "expired","pageSize" to 100)))
                assertEquals(listOf(13,3) to 2L,tasks(mapOf("state" to "expired","pageSize" to 100)),"Confirmation timeouts keep their existing visibility")
                assertFalse(501 in tasks(mapOf("showAll" to 0,"pageSize" to 100)).first)

            }
        } finally {try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}
    }
}
