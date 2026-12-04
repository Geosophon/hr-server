package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.db.configs
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.settings.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Only synthetic business data in the existing disposable-schema fixture; workers cannot send. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class MeetingArrangementDispatchDatabaseTest {
    @Test fun `dispatch history retains channel failures while explicit resends update the same copy calendar`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38138","--dubbo.protocol.port=22338","--solon.env=test","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.mail-capture.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--hr.livekit.enabled=false","--hr.rtcTranscription.enabled=false","--hr.wechat.message.enabled=false"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        var isolated:IsolatedRecruitmentFixture?=null
        try{
            isolated=IsolatedRecruitmentFixture()
            val staff=getSysDb().selects("select id,name from zz_user where code=?",configs{params("root")}).getRow(0)
            val root=RecruitmentDb.Actor(staff.getLong("id"),staff["name"].toString(),"employee")
            val company=Solon.context().getBean(CompanyService::class.java)
            val schedules=Solon.context().getBean(SchedulingService::class.java)
            val apps=Solon.context().getBean(ApplicationService::class.java)
            val meetings=Solon.context().getBean(TencentMeetings::class.java)
            val jobs=Solon.context().getBean(JobRepository::class.java)
            val addresses=listOf("合成地址甲1号","合成地址乙2号")
            val intro=mapOf("name" to "合成公司（非真实）","summary" to "合成验证","content" to "测试线下面试地址列表","contact" to "合成联系信息","addresses" to addresses)
            val draft=company.save(intro,root)
            assertEquals(addresses,draft["addresses"]);assertEquals(emptyList(),CompanyAddresses.available(RecruitmentDb.db()))
            company.publish(mapOf("id" to draft["id"],"expectedRevision" to 1),root)
            assertEquals(addresses,CompanyAddresses.available(RecruitmentDb.db()))
            val job=jobs.save(mapOf("jobCode" to "MEET_IT_${UUID.randomUUID().toString().take(8)}","title" to "线下面试合成岗位","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成城市","targetType" to "any","education" to "any","responsibilities" to "合成验证","requirements" to "非真实招聘"),JobAccess.Actor(root.id,root.name))
            val jobId=JobRules.positiveId(job["id"]);jobs.publish(jobId,1,JobAccess.Actor(root.id,root.name))
            val version=JobRules.positiveId(jobs.detail(jobId)["publishedVersionId"])
            lateinit var candidate:RecruitmentDb.Actor
            val appId=RecruitmentDb.tx{db->
                val cid=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "合成应聘者","phone" to "19"+RecruitmentDb.id().toString().takeLast(9),"status" to "active","profile" to "{}","revision" to 1),root)
                candidate=RecruitmentDb.Actor(cid,"合成应聘者","candidate")
                val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to cid,"kind" to "resume","fileName" to "synthetic.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),candidate)
                val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to cid,"assetId" to asset,"versionNo" to 1,"profile" to "{}","resumeText" to "合成简历","confirmed" to true),candidate)
                RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to cid,"jobId" to jobId,"jobVersionId" to version,"resumeVersionId" to resume,"state" to "interview_scheduled","currentRoundNo" to 1,"revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("profile" to mapOf("name" to candidate.name),"job" to mapOf("title" to "合成岗位")))),candidate)
            }
            val start=RecruitmentDb.now().plusDays(2)
            val id=RecruitmentDb.tx{db->
                val id=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to appId,"candidateId" to candidate.id,"roundNo" to 1,"mode" to "human","state" to "confirmed","revision" to 1,"startAt" to start,"endAt" to start.plusMinutes(30),"expiresAt" to start,"meetingMode" to "manual","meetingState" to "manual_ready","meetingUrl" to "https://meeting.tencent.com/dm/synthetic"),root)
                for((kind,person) in listOf("candidate" to candidate.id,"employee" to root.id))RecruitmentDb.insert(db,"hr_appointment_participant",mapOf("appointmentId" to id,"kind" to kind,"participantId" to person,"confirmed" to true),root)
                id
            }
            val firstInput=mapOf("id" to id,"expectedRevision" to 1,"meetingMode" to "offline","meetingAddress" to "合成会议室","verified" to true,"requestId" to "offline-request-001","ccEmployeeIds" to emptyList<String>())
            val first=schedules.meeting(firstInput,root) as Map<*,*>
            assertNotNull(first["sendId"])
            assertEquals(first["sendId"],(schedules.meeting(firstInput,root) as Map<*,*>)["sendId"],"Lost response retries replay before revision checking")
            val appointment=schedules.row(id,root)
            val app=apps.managed(RecruitmentDb.db(),appId,root)
            val copyId=JobRules.positiveId(RecruitmentDb.query(getSysDb(),"select distinct u.id from zz_user u join zz_tenant_application_user m on m.user_id=u.id where u.status=1 and u.id>0 and m.tenant_id=? and m.application_id=? and u.id<>? order by u.id limit 1",RecruitmentDb.scope+root.id).single()["id"])
            val copies=listOf(mapOf<String,Any?>("employeeId" to copyId.toString(),"employeeName" to "合成抄送人","member" to "synthetic-copy"))
            fun enqueue(request:String)=RecruitmentDb.tx{db->
                val current=schedules.row(id,root,db,true)
                MeetingArrangementDispatch.enqueue(db,current,app,mapOf("requestId" to request,"ccEmployeeIds" to listOf(copyId.toString())),root,resend=true,copyResolver={_,_->copies},connectionResolver={null})
            }
            val concurrent=java.util.concurrent.Executors.newFixedThreadPool(2)
            try{
                val barrier=java.util.concurrent.CountDownLatch(1)
                val futures=(1..2).map{concurrent.submit<Map<String,Any?>>{barrier.await();enqueue("copy-request-002")}}
                barrier.countDown()
                val results=futures.map{it.get(30,TimeUnit.SECONDS)}
                assertEquals(1,results.count{it["duplicate"]==false})
                assertEquals(1,results.count{it["duplicate"]==true})
            }finally{concurrent.shutdownNow()}
            val second=RecruitmentDb.query("select id from hr_meeting_arrangement_send where request_id=?",listOf("copy-request-002")).single()["id"]
            val deliveries=RecruitmentDb.query("select channel,recipient_role from hr_meeting_arrangement_delivery where send_id=?",listOf(JobRules.positiveId(second)))
            assertEquals(setOf("in_app","wecom","calendar"),deliveries.filter{it["recipientRole"]=="cc"}.map{it["channel"]}.toSet())
            var reject=true;var unknown=false
            val calls=mutableListOf<String>()
            val worker=object:MeetingCopyCalendar(Solon.context().getBean(PlatformWecom::class.java),Solon.context().getBean(MeetingDispatch::class.java)){
                override fun prepare(task:Map<String,Any?>,a:Map<String,Any?>,snapshot:Map<String,Any?>,operation:String)=Prepared(if(operation=="del")mapOf("schedule_id" to task["externalId"])else MeetingCopyCalendarRules.body(task,snapshot,"synthetic-copy","https://example.invalid/#/meeting-copies/"+task["desiredSendId"]),"synthetic-token")
                override fun request(operation:String,body:Map<String,Any?>,token:String):Map<String,Any?> {
                    calls.add(operation)
                    if(unknown)throw java.io.IOException("synthetic timeout")
                    if(reject)return mapOf("errcode" to 48002)
                    if(operation=="update"||operation=="del")assertEquals("synthetic-external-calendar",if(operation=="del")body["schedule_id"]else RecruitmentDb.jsonMap(body["schedule"])["schedule_id"])
                    return mapOf("errcode" to 0,"schedule_id" to "synthetic-external-calendar")
                }
            }
            worker.runOnce()
            assertEquals(listOf("add"),calls)
            assertEquals("failed",RecruitmentDb.query("select state from hr_meeting_copy_calendar where recipient_id=?",listOf(copyId)).single()["state"])
            reject=false
            val third=enqueue("copy-request-003")
            worker.runOnce()
            assertEquals(listOf("add","add"),calls)
            val fourth=enqueue("copy-request-004")
            worker.runOnce()
            assertEquals(listOf("add","add","update"),calls)
            assertEquals(1,RecruitmentDb.query("select id from hr_meeting_copy_calendar where recipient_id=?",listOf(copyId)).size)
            assertEquals("failed",RecruitmentDb.query("select state from hr_meeting_arrangement_delivery where send_id=? and recipient_role='cc' and channel='calendar'",listOf(JobRules.positiveId(second))).single()["state"],"An earlier failed attempt must never turn into the later send's success")
            assertEquals("synced",RecruitmentDb.query("select state from hr_meeting_arrangement_delivery where send_id=? and recipient_role='cc' and channel='calendar'",listOf(JobRules.positiveId(third["sendId"]))).single()["state"])
            assertEquals("synced",RecruitmentDb.query("select state from hr_meeting_arrangement_delivery where send_id=? and recipient_role='cc' and channel='calendar'",listOf(JobRules.positiveId(fourth["sendId"]))).single()["state"])
            assertEquals(appointment["revision"],schedules.row(id,root)["revision"],"Resending never changes the appointment revision")
            assertTrue(RecruitmentDb.query("select payload::text as payload from hr_notification_task where event_type=? and recipient_id=?",listOf(MeetingArrangementDispatch.EVENT,copyId)).all{RecruitmentDb.jsonMap(it["payload"])["title"]=="面试安排有更新-抄送"})
            val dataset=Solon.context().getBean(MeetingArrangementDataset::class.java)
            val history=dataset.history(mapOf("id" to id),root)
            val historyRows=history["items"] as List<*>
            assertEquals(4,historyRows.size)
            val page=dataset.history(mapOf("id" to id,"pageSize" to 2),root)
            assertEquals(2,(page["items"] as List<*>).size,"History query must honor its explicit page size; keys="+page.keys)
            assertNotNull(page["nextId"],"History cursor missing; page="+page)
            assertEquals(2,(dataset.history(mapOf("id" to id,"beforeId" to page["nextId"]),root)["items"] as List<*>).size)
            val detail=dataset.copyDetail(mapOf("sendId" to fourth["sendId"]),RecruitmentDb.Actor(copyId,"合成接收人","employee"))
            assertEquals(true,detail["active"])
            assertEquals("合成会议室",detail["meetingAddress"])
            assertFalse(detail.containsKey("snapshot"));assertFalse(detail.containsKey("copies"));assertFalse(detail.containsKey("resume"))
            assertFailsWith<ZZException>{dataset.copyDetail(mapOf("sendId" to fourth["sendId"]),RecruitmentDb.Actor(RecruitmentDb.id(),"其他员工","employee"))}
            assertFailsWith<ZZException>{MeetingArrangementDispatch.copies(listOf(RecruitmentDb.id().toString()),emptySet())}
            unknown=true
            enqueue("copy-request-005");worker.runOnce()
            assertEquals("unknown",RecruitmentDb.query("select state from hr_meeting_copy_calendar where recipient_id=?",listOf(copyId)).single()["state"])
            assertFailsWith<ZZException>{enqueue("copy-request-006")}
            assertEquals(5,RecruitmentDb.query("select id from hr_meeting_arrangement_send").size,"A rejected resend rolls back its history and notification tasks")
            // A cancellation never blindly recreates the event whose last outcome was unknown.
            RecruitmentDb.tx{db->MeetingArrangementDispatch.cancelCopies(db,id,root)}
            val before=calls.size;worker.runOnce();assertEquals(before,calls.size)
            assertEquals("unknown",RecruitmentDb.query("select state from hr_meeting_copy_calendar where recipient_id=?",listOf(copyId)).single()["state"])
            // Automatic online confirmation creates a batch without adding candidate notifications or regenerating meetings.
            val autoId=RecruitmentDb.tx{db->
                val aid=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to appId,"candidateId" to candidate.id,"roundNo" to 2,"mode" to "human","state" to "confirmed","revision" to 1,"startAt" to start,"endAt" to start.plusMinutes(30),"expiresAt" to start,"meetingMode" to "auto","meetingState" to "auto_ready","meetingProvider" to "wecom","meetingUrl" to "https://work.weixin.qq.com/webapp/tm/SYNTHETIC"),root)
                RecruitmentDb.insert(db,"hr_appointment_participant",mapOf("appointmentId" to aid,"kind" to "employee","participantId" to root.id,"confirmed" to true),root)
                aid
            }
            val preview=mapOf<String,Any?>("employees" to listOf(mapOf("employeeId" to root.id.toString(),"employeeName" to "合成面试官","member" to "synthetic-member")),"copies" to emptyList<Any>(),"calendarPurpose" to "hr_reminder","calendarRecipient" to mapOf("employeeId" to root.id.toString(),"employeeName" to "合成HR"),"calendar" to mapOf("schedule" to mapOf("summary" to "HR面试跟进提醒 · 合成职位")),"message" to "合成会议安排","meetingUrl" to "https://work.weixin.qq.com/webapp/tm/SYNTHETIC","connectionId" to "123","appId" to "456")
            val task=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_meeting_task",mapOf("appointmentId" to autoId,"appointmentRevision" to 1,"operation" to "create","provider" to "wecom","state" to "ready","revision" to 1,"requestMarker" to "synthetic-batch-auto","meetingUrl" to preview["meetingUrl"],"providerContext" to RecruitmentDb.encode(mapOf("calendarAudience" to "organizer")),"previewPayload" to RecruitmentDb.encode(preview),"sendState" to "awaiting_confirmation"),root)}
            val automatic=RecruitmentDb.tx{db->Solon.context().getBean(MeetingDispatch::class.java).confirmInside(db,mapOf("id" to task,"expectedRevision" to 1,"previewRevision" to 1,"requestId" to "auto-request-001"),root,schedules.row(autoId,root,db,true),RecruitmentDb.row(db,"hr_meeting_task",task,MeetingDispatch.COLUMNS,true),app,preview)}
            assertNotNull(automatic["sendId"])
            val autoDeliveries=RecruitmentDb.query("select recipient_kind,recipient_role,channel from hr_meeting_arrangement_delivery where send_id=?",listOf(JobRules.positiveId(automatic["sendId"])))
            assertEquals(3,autoDeliveries.size)
            assertTrue(autoDeliveries.all{it["recipientKind"]=="employee"})
            assertEquals("hr_reminder",autoDeliveries.single{it["channel"]=="calendar"}["recipientRole"])
            assertEquals(1,RecruitmentDb.query("select id from hr_meeting_task where appointment_id=?",listOf(autoId)).size)
            // LiveKit still sends the interviewer calendar, and now also schedules the arranging HR.
            val liveId=RecruitmentDb.tx{db->
                val aid=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to appId,"candidateId" to candidate.id,"roundNo" to 3,"mode" to "human","state" to "confirmed","revision" to 1,"startAt" to start,"endAt" to start.plusMinutes(30),"expiresAt" to start,"meetingMode" to "auto","meetingState" to "auto_ready","meetingProvider" to "livekit","meetingUrl" to "https://example.invalid/staff-room"),root)
                RecruitmentDb.insert(db,"hr_appointment_participant",mapOf("appointmentId" to aid,"kind" to "employee","participantId" to copyId,"confirmed" to true),root)
                aid
            }
            val livePreview=preview.filterKeys{it !in setOf("calendarPurpose","calendarRecipient")}+mapOf("employees" to copies,"employeeId" to copyId.toString(),"employeeName" to "合成面试官","meetingUrl" to "https://example.invalid/staff-room")
            val liveTask=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_meeting_task",mapOf("appointmentId" to liveId,"appointmentRevision" to 1,"operation" to "create","provider" to "livekit","state" to "ready","revision" to 1,"requestMarker" to "synthetic-live-hr","meetingUrl" to livePreview["meetingUrl"],"providerContext" to "{}","previewPayload" to RecruitmentDb.encode(livePreview),"sendState" to "awaiting_confirmation"),root)}
            val liveSend=RecruitmentDb.tx{db->Solon.context().getBean(MeetingDispatch::class.java).confirmInside(db,mapOf("expectedRevision" to 1,"previewRevision" to 1,"requestId" to "live-hr-request-001"),root,schedules.row(liveId,root,db,true),RecruitmentDb.row(db,"hr_meeting_task",liveTask,MeetingDispatch.COLUMNS,true),app,livePreview)}
            val liveCalendars=RecruitmentDb.query("select recipient_id,recipient_role from hr_meeting_arrangement_delivery where send_id=? and channel='calendar'",listOf(JobRules.positiveId(liveSend["sendId"])))
            assertEquals(setOf(copyId.toString(),root.id.toString()),liveCalendars.map{it["recipientId"].toString()}.toSet())
            assertEquals("hr_reminder",liveCalendars.single{it["recipientId"].toString()==root.id.toString()}["recipientRole"])
            // The first sender is neither the interviewer nor the later sender.
            val originalHr=RecruitmentDb.Actor(copyId,"合成首次发送HR","employee")
            val hrAppointment=RecruitmentDb.tx{db->
                val aid=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to appId,"candidateId" to candidate.id,"roundNo" to 3,"mode" to "human","state" to "confirmed","revision" to 1,"startAt" to start,"endAt" to start.plusMinutes(30),"expiresAt" to start,"meetingMode" to "offline","meetingState" to "manual_ready","meetingAddress" to "合成会议室"),root)
                RecruitmentDb.insert(db,"hr_appointment_participant",mapOf("appointmentId" to aid,"kind" to "employee","participantId" to root.id,"confirmed" to true),root)
                aid
            }
            fun sendBy(request:String,sender:RecruitmentDb.Actor,cc:Boolean=false)=RecruitmentDb.tx{db->
                MeetingArrangementDispatch.enqueue(db,schedules.row(hrAppointment,root,db,true),app,mapOf("requestId" to request,"ccEmployeeIds" to if(cc)listOf(copyId.toString())else emptyList<String>()),sender,
                    copyResolver={_,_->if(cc)copies else emptyList()},connectionResolver={null})
            }
            val original=sendBy("original-hr-send-001",originalHr)
            val resent=sendBy("another-hr-send-002",root)
            assertEquals(resent["sendId"],sendBy("another-hr-send-002",root)["sendId"],"Retry of the same click must not send another HR notice")
            val selfResent=sendBy("original-hr-send-003",originalHr)
            for(result in listOf(resent,selfResent)){
                val batch=MeetingArrangementDispatch.send(RecruitmentDb.db(),JobRules.positiveId(result["sendId"]))
                assertEquals(copyId.toString(),RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(batch["snapshot"])["originalHr"])["employeeId"])
                val notices=RecruitmentDb.query("select d.recipient_id,d.channel,d.recipient_role,n.payload::text as payload from hr_meeting_arrangement_delivery d join hr_notification_task n on n.id=d.notification_task_id where d.send_id=? and d.recipient_role='hr_reminder'",listOf(JobRules.positiveId(result["sendId"])))
                assertEquals(setOf("in_app","wecom"),notices.map{it["channel"]}.toSet())
                assertTrue(notices.all{it["recipientId"].toString()==copyId.toString()})
                assertTrue(notices.all{RecruitmentDb.jsonMap(it["payload"])["noticeDescription"].toString().contains("跟进")})
            }
            assertEquals(root.id.toString(),MeetingArrangementDispatch.send(RecruitmentDb.db(),JobRules.positiveId(resent["sendId"]))["founder"].toString(),"History records the actual resender independently")
            val originalDelivery=RecruitmentDb.query("select channel,calendar_sync_id from hr_meeting_arrangement_delivery where send_id=? and recipient_role='hr_reminder'",listOf(JobRules.positiveId(original["sendId"])))
            assertEquals(listOf("calendar"),originalDelivery.map{it["channel"]},"First send creates an HR calendar without adding another message")
            val hrCalendarId=originalDelivery.single()["calendarSyncId"]
            for(result in listOf(resent,selfResent))assertEquals(hrCalendarId,RecruitmentDb.query("select calendar_sync_id from hr_meeting_arrangement_delivery where send_id=? and recipient_role='hr_reminder' and channel='calendar'",listOf(JobRules.positiveId(result["sendId"]))).single()["calendarSyncId"],"Another sender must update the original HR calendar")
            val alsoCopied=sendBy("original-hr-cc-004",root,true)
            val copiedNotices=RecruitmentDb.query("select channel,recipient_role from hr_meeting_arrangement_delivery where send_id=? and recipient_id=? and channel in ('in_app','wecom')",listOf(JobRules.positiveId(alsoCopied["sendId"]),copyId))
            assertEquals(2,copiedNotices.size,"Original HR already copied receives one notice per channel")
            assertTrue(copiedNotices.all{it["recipientRole"]=="cc"})
            val copiedCalendar=RecruitmentDb.query("select calendar_sync_id,recipient_role from hr_meeting_arrangement_delivery where send_id=? and recipient_id=? and channel='calendar'",listOf(JobRules.positiveId(alsoCopied["sendId"]),copyId)).single()
            assertEquals(hrCalendarId,copiedCalendar["calendarSyncId"],"Selecting HR as a copy reuses their existing calendar")
            assertEquals("cc",copiedCalendar["recipientRole"])
            assertTrue(RecruitmentDb.query("select id from hr_meeting_copy_calendar where appointment_id=?",listOf(autoId)).isEmpty(),"Existing WeCom HR reminder must not be duplicated")
            // Exercise the real queue/worker lifecycle with synthetic API responses and an authorized HR sender.
            unknown=false;worker.runOnce()
            for((index,ending) in listOf("cancelled","replaced").withIndex()){
                val calendarAppointment=RecruitmentDb.tx{db->
                    val aid=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to appId,"candidateId" to candidate.id,"roundNo" to index+4,"mode" to "human","state" to "confirmed","revision" to 1,"startAt" to start,"endAt" to start.plusMinutes(30),"expiresAt" to start,"meetingMode" to if(index==0)"offline"else"manual","meetingState" to "manual_ready","meetingAddress" to "合成会议室","meetingUrl" to if(index==0)null else"https://meeting.tencent.com/dm/synthetic"),root)
                    RecruitmentDb.insert(db,"hr_appointment_participant",mapOf("appointmentId" to aid,"kind" to "employee","participantId" to copyId,"confirmed" to true),root)
                    aid
                }
                fun sendCalendar(request:String)=RecruitmentDb.tx{db->MeetingArrangementDispatch.enqueue(db,schedules.row(calendarAppointment,root,db,true),app,mapOf("requestId" to request),root,connectionResolver={null})}
                val initial=sendCalendar("hr-lifecycle-$index-initial")
                assertEquals(initial["sendId"],sendCalendar("hr-lifecycle-$index-initial")["sendId"])
                val beforeLifecycle=calls.size
                worker.runOnce()
                val calendarRow=RecruitmentDb.query("select id,state,external_id from hr_meeting_copy_calendar where appointment_id=?",listOf(calendarAppointment)).single()
                assertEquals("synced",calendarRow["state"])
                assertEquals(listOf("add"),calls.drop(beforeLifecycle))
                RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_appointment",calendarAppointment,mapOf("startAt" to start.plusDays(1),"endAt" to start.plusDays(1).plusMinutes(30),"revision" to 2),root)}
                sendCalendar("hr-lifecycle-$index-update");worker.runOnce()
                val updatedCalendar=RecruitmentDb.query("select id,external_id,desired_revision from hr_meeting_copy_calendar where appointment_id=?",listOf(calendarAppointment)).single()
                assertEquals(calendarRow["id"],updatedCalendar["id"])
                assertEquals(calendarRow["externalId"],updatedCalendar["externalId"])
                assertEquals("2",updatedCalendar["desiredRevision"].toString())
                RecruitmentDb.tx{db->
                    RecruitmentDb.update(db,"hr_appointment",calendarAppointment,mapOf("state" to ending,"revision" to 3),root)
                    schedules.cancelTasks(db,calendarAppointment,root)
                }
                worker.runOnce()
                assertEquals(listOf("add","update","del"),calls.drop(beforeLifecycle),"Cancellation/replacement deletes the same HR event")
                assertEquals("cancelled",RecruitmentDb.query("select state from hr_meeting_copy_calendar where appointment_id=?",listOf(calendarAppointment)).single()["state"])
            }
            // A disabled development instance must not claim or recover shared WeCom work.
            RecruitmentDb.tx{db->
                RecruitmentDb.update(db,"hr_meeting_task",task,mapOf("state" to "pending"),root)
                for(table in listOf("hr_calendar_sync","hr_meeting_copy_calendar"))
                    RecruitmentDb.execute(db,"update $table set state='running',lease_until=? where tenant_id=? and application_id=?",listOf(RecruitmentDb.now().minusMinutes(10))+RecruitmentDb.scope)
            }
            val tables=listOf("hr_meeting_task","hr_calendar_sync","hr_meeting_copy_calendar","hr_meeting_arrangement_delivery")
            fun receipts()=tables.associateWith{table->RecruitmentDb.query("select * from $table order by id")}
            val originalSwitch=Solon.cfg().get("hr.wecom.api-enabled").orEmpty()
            Solon.cfg().put("hr.wecom.api-enabled","false")
            try{
                val saved=receipts();val called=calls.toList()
                Solon.context().getBean(CalendarWorker::class.java).runOnce()
                worker.runOnce()
                meetings.runOnce()
                assertEquals(saved,receipts(),"Disabled workers leave pending meetings, expired calendar leases and send history untouched")
                assertEquals(called,calls,"No external calendar request may run")
            }finally{Solon.cfg().put("hr.wecom.api-enabled",originalSwitch)}
        }finally{
            try{isolated?.close()}finally{redis.shutdown(0,1,TimeUnit.SECONDS);Solon.stopBlock(false,0)}
        }
    }
}
