package com.zz.platform.sd.hr.digest

import com.zz.platform.sd.core.holder.PlatformHolder
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.logging.FailureLog
import com.zz.platform.sd.hr.recruitment.*
import org.noear.solon.Solon
import org.noear.solon.annotation.*
import org.noear.solon.core.event.AppLoadEndEvent
import org.noear.solon.core.event.EventListener
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Component(index = 1000)
class AiDigestWorker(private val sources: AiDigestSources, private val service: AiDigestService) : EventListener<AppLoadEndEvent> {
    private val clock = Executors.newSingleThreadScheduledExecutor { Thread(it, "hr-ai-digest").apply { isDaemon = true } }
    override fun onEvent(event: AppLoadEndEvent) {
        if (!AiDigestService.enabled()) return
        clock.scheduleWithFixedDelay({ try { runOnce() } catch (e: Exception) { FailureLog.warn("digest.poll.failed", e) } }, 20, 15, TimeUnit.SECONDS)
    }
    @Destroy fun close() { clock.shutdownNow() }
    fun runOnce() {
        if (!AiDigestService.enabled()) return
        val automatic = Solon.cfg().get("solon.env", "dev") != "dev" && WecomEnvironment.enabled()
        CandidateHolder.clear(); PlatformHolder.clear()
        try {
            if (automatic) service.schedule()
            val record = RecruitmentDb.tx { db ->
                // Older automatic tasks include sending. Manual collection can run independently.
                val eligible = "tenant_id=? and application_id=? and state in ('queued','collecting','generating') and (?=true or config_snapshot->>'manualReview'='true')"
                val scope = RecruitmentDb.scope + automatic
                val candidate = RecruitmentDb.query(db, "select * from hr_ai_digest where $eligible and id=(select id from hr_ai_digest where $eligible order by found_time,id limit 1) and available_at<=? and (lease_until is null or lease_until<=?) order by found_time,id limit 1 for update skip locked", scope + scope + listOf(RecruitmentDb.now(), RecruitmentDb.now())).firstOrNull() ?: return@tx null
                val token = UUID.randomUUID().toString()
                val next = candidate + mapOf("leaseToken" to token, "state" to if (candidate["state"] == "queued") "collecting" else candidate["state"])
                RecruitmentDb.update(db, "hr_ai_digest", JobRules.positiveId(candidate["id"]), mapOf("leaseToken" to token, "leaseUntil" to RecruitmentDb.now().plusMinutes(15), "state" to next["state"]), RecruitmentDb.system)
                next
            }
            if (record == null) { sources.collect(); return }
            val id = JobRules.positiveId(record["id"])
            try {
                if (RecruitmentDb.now() > RecruitmentDb.instant(record["foundTime"]).plusHours(2)) JobRules.fail("生成任务超过2小时，请重新发起", 409)
                if (RecruitmentDb.jsonMap(record["callRefs"])["candidateIds"] == null) sources.collect(record["triggerKind"] == "manual")
                service.advance(record)
            } catch (e: Exception) {
                FailureLog.warn("digest.generate.failed", e, "digestId" to id)
                RecruitmentDb.tx { db -> RecruitmentDb.updateWhere(db, "hr_ai_digest", mapOf("state" to if (e is ZZException && e.code == 503) "blocked" else "failed", "errorMessage" to ((e as? ZZException)?.message ?: "快递生成失败，请检查来源和模型配置").take(1000), "leaseToken" to null, "leaseUntil" to null), "id=? and lease_token=?", listOf(id, record["leaseToken"]), RecruitmentDb.system) }
            }
        } finally { CandidateHolder.clear(); PlatformHolder.clear() }
    }
}
