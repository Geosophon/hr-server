package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.service.AnylineService
import org.noear.solon.Solon
import java.time.LocalDateTime

/** Queue-side checks use persisted sources, independently of the orchestration process. */
object ScreeningEvolutionState {
    const val SOURCE = "screening_evolution"
    fun enabled() = Solon.cfg().getBool("hr.screening-evolution.enabled", false)
    fun ready(db: AnylineService<*> = RecruitmentDb.db()): Boolean = RecruitmentDb.query(db, """
        select to_regclass('hr_screening_evolution_config') is not null
          and to_regclass('hr_screening_evolution_run') is not null
          and to_regclass('hr_screening_evolution_case') is not null
          and to_regclass('hr_screening_evolution_run_case') is not null
          and to_regclass('hr_screening_evolution_probe') is not null
          and exists(select 1 from information_schema.columns where table_schema=current_schema()
            and table_name='hr_agent_task' and column_name='execute_before') as ready
    """).single()["ready"] == true

    fun source(db: AnylineService<*>, probeId: Any?): Map<String, Any?>? = RecruitmentDb.query(db, """
        select p.state as probe_state,p.call_id,p.model_id,r.state,r.snapshot::text as run_snapshot,
          c.snapshot::text as config,c.revision as config_revision,a.revision as agent_revision,a.status,
          a.current_version_id,m.revision as model_revision
        from hr_screening_evolution_probe p
        join hr_screening_evolution_run r on r.tenant_id=p.tenant_id and r.application_id=p.application_id and r.id=p.run_id
        join hr_screening_evolution_config c on c.tenant_id=r.tenant_id and c.application_id=r.application_id and c.id=r.config_id
        join hr_agent a on a.tenant_id=r.tenant_id and a.application_id=r.application_id and a.id=r.agent_id
        join hr_llm_model m on m.tenant_id=p.tenant_id and m.application_id=p.application_id and m.id=p.model_id
        where p.tenant_id=? and p.application_id=? and p.id=?
    """, RecruitmentDb.scope + probeId).firstOrNull()

    fun current(row: Map<String, Any?>, callId: Any?): Boolean {
        val snapshot = RecruitmentDb.jsonMap(row["runSnapshot"])
        val config = RecruitmentDb.jsonMap(row["config"])
        val revisions = RecruitmentDb.jsonMap(snapshot["modelRevisions"])
        return enabled() && config["enabled"] == true && row["status"] == "published" &&
            row["state"] in ScreeningEvolutionRules.activeStates + "waiting_window" && row["probeState"] == "queued" &&
            row["callId"].toString() == callId.toString() &&
            snapshot["configRevision"].toString() == row["configRevision"].toString() &&
            snapshot["agentRevision"].toString() == row["agentRevision"].toString() &&
            snapshot["versionId"].toString() == row["currentVersionId"].toString() &&
            revisions[row["modelId"].toString()].toString() == row["modelRevision"].toString()
    }

    fun allowed(probeId: Any?, callId: Any?, now: LocalDateTime = ScreeningEvolutionRules.now()): Boolean {
        val source = source(RecruitmentDb.db(), probeId) ?: return false
        return current(source, callId) && ScreeningEvolutionRules.inWindow(RecruitmentDb.jsonMap(source["config"]), now)
    }
}
