package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.job.JobRepository
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import kotlin.test.*

/** Read-only development database smoke check: no job, application or AI task writes. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class AgentJobContextDatabaseTest {
    @Test fun `real scoped query enriches private request without changing public job or source snapshot`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--hr.agent-queue.scope=fixture_AgentJobContextDatabaseTest","--solon.env=test"))
        try {
            val row=RecruitmentDb.query("select j.id,j.revision,j.internal_note,j.published_version_id,v.snapshot::text as snapshot from hr_job j join hr_job_version v on v.id=j.published_version_id and v.job_id=j.id and v.tenant_id=j.tenant_id and v.application_id=j.application_id where j.tenant_id=? and j.application_id=? and j.status='published' and j.archived=false order by j.id limit 1",RecruitmentDb.scope).firstOrNull()
            assertNotNull(row,"Read-only smoke check needs one published development job")
            val public=RecruitmentDb.jsonMap(row["snapshot"])
            val snapshot=mapOf("job" to public,"resumeData" to mapOf("skills" to listOf("SQL")))
            val app=mapOf("jobId" to row["id"],"jobVersionId" to row["publishedVersionId"],"snapshot" to snapshot)
            val input=RecruitmentDb.tx{db->AgentJobContext.application(db,app)}
            val privateJob=RecruitmentDb.jsonMap(input["job"])
            assertEquals(row["internalNote"],privateJob["internalNote"])
            assertEquals(public["publicNote"],privateJob["publicNote"])
            assertEquals(row["revision"],RecruitmentDb.jsonMap(privateJob["_internalContext"])["jobRevision"])
            for(kind in listOf("screen","questions","report")){
                val prepared=AgentContracts.prepareInput(kind,input)
                assertEquals(privateJob,prepared["job"])
            }
            val prepared=JobRecommendationContract.prepare(mapOf("jobs" to listOf(privateJob+("jobId" to row["id"])),"resume" to input["resumeData"]))
            assertEquals(privateJob["internalNote"],RecruitmentDb.jsonMap((prepared["jobs"] as List<*>).single())["internalNote"])
            assertEquals(public,snapshot["job"])
            val candidateView=Solon.context().getBean(JobRepository::class.java).publicDetail(mapOf("id" to row["id"]))
            assertFalse(candidateView.containsKey("internalNote"));assertFalse(candidateView.containsKey("_internalContext"))
        } finally { Solon.stopBlock() }
    }
}
