package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.UUID
import kotlin.test.*

@EnabledIfSystemProperty(named = "hr.integration", matches = "true")
class WecomTaskIsolationDatabaseTest {
    @Test fun `disabled instance leaves WeCom receipts untouched and still claims other notifications`() {
        ConfigTable.IS_LOG_SQL_PARAM = false
        ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR = false
        Solon.start(HrServerApp::class.java, arrayOf("--server.port=38152", "--dubbo.protocol.port=22352",
            "--solon.env=test", "--hr.wecom.api-enabled=false", "--hr.worker.enabled=false",
            "--hr.agent-queue.enabled=false", "--hr.mail-capture.enabled=false", "--hr.offer.documents.enabled=false",
            "--hr.meeting.enabled=false", "--hr.livekit.enabled=false", "--hr.rtcTranscription.enabled=false"))
        val redis = Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        try {
            IsolatedRecruitmentFixture().use {
                val due = RecruitmentDb.now().minusMinutes(10)
                fun notice(channel: String, state: String = "pending") = RecruitmentDb.tx { db ->
                    RecruitmentDb.insert(db, "hr_notification_task", mapOf("eventType" to "synthetic",
                        "recipientKind" to "employee", "recipientId" to 1L, "channel" to channel, "state" to state,
                        "dedupeKey" to UUID.randomUUID().toString(), "payload" to "{}", "availableAt" to due,
                        "leaseUntil" to if (state == "running") due else null, "attempts" to 0), RecruitmentDb.system)
                }
                // More than the batch limit: skipped tasks must not starve station/SMS/WeChat work.
                repeat(12) { notice("wecom") }
                notice("wecom", "running")
                val others = listOf("in_app", "sms", "wechat").map { notice(it) }.toSet()
                fun receipts() = RecruitmentDb.query("select * from hr_notification_task where channel='wecom' order by id")
                val before = receipts()
                val worker = Solon.context().getBean(RecruitmentWorker::class.java)
                val claim = RecruitmentWorker::class.java.getDeclaredMethod("claim", String::class.java, java.lang.Long::class.java)
                    .apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                val claimed = claim.invoke(worker, "hr_notification_task", null) as List<Map<String, Any?>>
                assertEquals(others, claimed.map { it["id"].toString().toLong() }.toSet())
                assertEquals(before, receipts(), "No lease, attempt, error or state may change on the disabled instance")
                Solon.context().getBean(CalendarWorker::class.java).runOnce()
                Solon.context().getBean(MeetingCopyCalendar::class.java).runOnce()
                assertFalse(Solon.context().getBean(PlatformWecom::class.java).ready())
                // An enabled instance can still acquire the untouched queue. Never deliver these synthetic tasks.
                Solon.cfg().put("hr.wecom.api-enabled", "true")
                val serverClaim = claim.invoke(worker, "hr_notification_task", null) as List<*>
                assertEquals(10, serverClaim.size)
            }
        } finally {
            redis.shutdown()
            Solon.stop()
        }
    }
}
