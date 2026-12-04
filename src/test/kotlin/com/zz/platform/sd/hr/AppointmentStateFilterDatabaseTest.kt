package com.zz.platform.sd.hr

import com.zz.platform.sd.core.dataset.*
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.holder.PlatformHolder
import com.zz.platform.sd.core.model.*
import com.zz.platform.sd.core.tool.SessionContextHolder
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.Date
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named = "hr.integration", matches = "true")
class AppointmentStateFilterDatabaseTest {
    @Test fun `visibility and state filters apply before counting and paging on every request`() {
        ConfigTable.IS_LOG_SQL_PARAM = false
        ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR = false
        Solon.start(HrServerApp::class.java, arrayOf("--server.port=38114", "--dubbo.protocol.port=22314", "--hr.worker.enabled=false", "--hr.agent-queue.enabled=false", "--hr.offer.documents.enabled=false", "--hr.meeting.enabled=false", "--solon.env=test"))
        val redis = Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        try {
            val root = RecruitmentDb.query(getSysDb(), "select id,name from zz_user where code='root'").single()
            PlatformHolder.setTenant("zz")
            PlatformHolder.setApplication("hr")
            SessionContextHolder.withSession(Session("synthetic-appointment-filter", Date(), User(code = "root", name = root["name"].toString()).apply { id = JobRules.positiveId(root["id"]) }, listOf("root"))) {
                RecruitmentDb.tx { db ->
                    RecruitmentDb.execute(db, "create temporary table hr_application (id bigint,job_id bigint,archived boolean) on commit drop", emptyList())
                    RecruitmentDb.execute(db, "create temporary table hr_interview_schedule (id bigint,application_record_id bigint,tenant_id text,application_id text,state text) on commit drop", emptyList())
                    RecruitmentDb.execute(db, "insert into hr_application values (1,10,false),(2,10,true)", emptyList())
                    val states = listOf("cancelled", "confirmed", "replaced", "completed", "expired", "no_show", "awaiting_interviewer", "awaiting_candidate", "declined", "proposed")
                    states.forEachIndexed { index, state ->
                        RecruitmentDb.execute(db, "insert into hr_interview_schedule values (?,1,'zz','hr',?)", listOf(index + 1, state))
                    }
                    RecruitmentDb.execute(db, "insert into hr_interview_schedule values (11,1,'foreign','hr','cancelled'),(12,1,'zz','other','cancelled'),(13,2,'zz','hr','cancelled')", emptyList())
                    val listing = AppointmentList().apply {
                        applicationId = "hr"; modelId = "recruitment"; datasetId = "appointments"
                        initialize(DatasetConfig(
                            table = TableConfig("hr_interview_schedule", "t1"),
                            joins = JoinTableConfig(joins = listOf(JoinConfig(type = "INNER", table = "hr_application", alias = "a", conditions = "a.id=t1.application_record_id")), cols = listOf("t1.id", "t1.state")),
                            conditions = ConditionConfig(items = listOf(ConditionItem(key = "state", var_ = "t1.state"))),
                            order = listOf("t1.id asc")
                        ))
                    }
                    fun query(input: Map<String, Any?> = emptyMap()): Pair<List<Int>, Long> {
                        val result = listing.execute(Context(ZZUrl("hr", "qw", "appointmentList", "search"), mutableMapOf("recruitment.appointments" to (mapOf("page" to 1, "pageSize" to 2) + input)))) as Map<*, *>
                        val ids = (result["data"] as List<*>).map { RecruitmentDb.jsonMap(it)["id"].toString().toInt() }
                        val count = ((result["pagination"] as Map<*, *>)["count"] as Number).toLong()
                        return ids to count
                    }
                    assertEquals(listOf(2, 4) to 7L, query())
                    assertEquals(listOf(6, 7) to 7L, query(mapOf("page" to 2)))
                    assertEquals(listOf(1, 2) to 10L, query(mapOf("showAll" to 1)))
                    for ((index, state) in states.withIndex()) {
                        val hidden = state in listOf("cancelled", "replaced", "expired")
                        assertEquals((if (hidden) emptyList() else listOf(index + 1)) to (if (hidden) 0L else 1L), query(mapOf("state" to state)))
                        assertEquals(listOf(index + 1) to 1L, query(mapOf("showAll" to true, "state" to state)))
                    }
                    assertEquals(listOf(2, 4) to 7L, query(mapOf("showAll" to 0)))
                    assertEquals(listOf(2, 4) to 7L, query(), "Showing all must not leak into the next default request")
                }
            }
        } finally {
            PlatformHolder.clear()
            try { Solon.stopBlock() } finally { redis.shutdown(0, 5, TimeUnit.SECONDS) }
        }
    }
}
