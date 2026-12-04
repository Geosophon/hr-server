package com.zz.platform.sd.hr.recruitment

import com.fasterxml.jackson.databind.ObjectMapper
import com.zz.platform.sd.core.db.configs
import com.zz.platform.sd.core.db.getDb
import com.zz.platform.sd.core.db.transaction
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.logging.FailureLog
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRules
import org.anyline.service.AnylineService
import org.noear.solon.cloud.CloudClient
import java.sql.Timestamp
import java.time.*

/** All runtime access uses the trusted recruitment deployment scope, never request headers. */
object RecruitmentDb {
    val json = ObjectMapper()
    val scope get() = listOf(JobAccess.TENANT, "hr")
    fun db() = getDb(tenantId=JobAccess.TENANT,applicationId="hr")
    fun now() = LocalDateTime.now(ZoneOffset.UTC)
    fun id() = CloudClient.id().generate()
    fun snake(field:String)=field.replace(Regex("[A-Z]")){"_"+it.value.lowercase()}
    fun query(db:AnylineService<*>,sql:String,values:List<Any?> = emptyList()):List<Map<String,Any?>> =
        db.selects(sql,configs{params(*values.toTypedArray())}).map { row->row.entries.associate { (key,value)->
            val field=Regex("_([a-z])").replace(key.lowercase()){it.groupValues[1].uppercase()}
            field to normalizeValue(key.lowercase(),value)
        } }
    private val timeColumns=setOf("next_due_at","watermark","history_at","cursor_at","cutoff_at","execute_before","window_end","generated_at","next_poll_at","last_success_at","found_time","update_time","expires_at","revoked_at","published_at","lease_until","started_at","ended_at","start_at","end_at","available_at","confirmed_at","submitted_at","accepted_at","delivered_at","read_at","used_at","last_test_at","test_lease_until","range_start","range_end","staff_confirmed_at","candidate_confirmed_at","contact_confirmed_at","claimed_at","window_start","due_at","last_event_at","last_seen_at","joined_at","left_at","finished_at","approved_at","sent_at","responded_at","recorded_at")
    fun normalizeValue(column:String,value:Any?):Any?=when {
        value is Long->value.toString()
        value is Timestamp->value.toLocalDateTime().toString()+"Z"
        value is LocalDateTime->value.toString()+"Z"
        value is String && column in timeColumns && value.length>=19 && value[4]=='-'->value.replace(' ','T').let{if(it.endsWith("Z")||Regex(".*[+-][0-9]{2}:[0-9]{2}$").matches(it))it else it+"Z"}
        else->value
    }
    fun query(sql:String,values:List<Any?> = emptyList())=query(db(),sql,values)
    fun execute(db:AnylineService<*>,sql:String,values:List<Any?>)=db.execute(1,sql,listOf(values))
    fun execute(sql:String,values:List<Any?>)=execute(db(),sql,values)
    fun <T> tx(block:(AnylineService<*>)->T):T {
        try { val connection=db();return connection.transaction{block(connection)} }
        catch(e:Exception){generateSequence<Throwable>(e){it.cause}.filterIsInstance<ZZException>().firstOrNull()?.let{throw it}
            FailureLog.error("database.transaction.failed",e)
            throw ZZException(code=500,message="招聘操作暂时失败，请稍后重试",cause=FailureLog.safeCause(e))}
    }
    /** Compose queue operations inside an existing transaction without committing it in a nested helper. */
    fun <T> inTransaction(existing:AnylineService<*>?,block:(AnylineService<*>)->T):T = if(existing==null)tx(block)else block(existing)
    data class Actor(val id:Long,val name:String,val type:String)
    val system=Actor(0,"招聘后台任务","system")
    fun insert(db:AnylineService<*>,table:String,data:Map<String,Any?>,actor:Actor,entityId:Long=id()):Long {
        check(table in tables)
        val record=linkedMapOf<String,Any?>("id" to entityId,"tenant_id" to JobAccess.TENANT,"application_id" to "hr")
        data.forEach{(k,v)->record[snake(k)]=v}
        val time=now();record.putAll(mapOf("founder" to actor.id,"founder_name" to actor.name,"found_time" to time,"updater" to actor.id,"updater_name" to actor.name,"update_time" to time,"actor_type" to actor.type))
        execute(db,"insert into $table (${record.keys.joinToString()}) values (${record.keys.joinToString{if(it in jsonColumns) "cast(? as jsonb)" else "?"}})",record.values.toList())
        return entityId
    }
    fun update(db:AnylineService<*>,table:String,entityId:Long,data:Map<String,Any?>,actor:Actor):Long {
        check(table in tables);val record=data.mapKeys{snake(it.key)}+mapOf("updater" to actor.id,"updater_name" to actor.name,"update_time" to now(),"actor_type" to actor.type)
        return execute(db,"update $table set ${record.keys.joinToString{it+"="+if(it in jsonColumns)"cast(? as jsonb)" else "?"}} where tenant_id=? and application_id=? and id=?",record.values.toList()+scope+entityId)
    }
    /** Only service-owned predicates are accepted; caller supplies bound values and the real actor. */
    fun updateWhere(db:AnylineService<*>,table:String,data:Map<String,Any?>,where:String,params:List<Any?>,actor:Actor,incrementRevision:Boolean=false):Long {
        check(table in tables)
        val record=data.mapKeys{snake(it.key)}+mapOf("updater" to actor.id,"updater_name" to actor.name,"update_time" to now(),"actor_type" to actor.type)
        val assignments=record.keys.joinToString{it+"="+if(it in jsonColumns)"cast(? as jsonb)" else "?"}+if(incrementRevision)",revision=revision+1" else ""
        return execute(db,"update $table set $assignments where tenant_id=? and application_id=? and ($where)",record.values.toList()+scope+params)
    }
    fun row(db:AnylineService<*>,table:String,entityId:Long,columns:String,lock:Boolean=false):Map<String,Any?> {
        check(table in tables)
        return query(db,"select $columns from $table where tenant_id=? and application_id=? and id=?"+if(lock)" for update" else "",scope+entityId).firstOrNull()?:JobRules.fail("记录不存在",404)
    }
    fun jsonMap(value:Any?):Map<String,Any?> = if(value==null)emptyMap() else if(value is Map<*,*>)value.entries.associate{it.key.toString() to it.value} else json.readValue(value.toString(),Map::class.java).entries.associate{it.key.toString() to it.value}
    fun jsonList(value:Any?):List<Map<String,Any?>> = if(value==null)emptyList() else json.readValue(value.toString(),List::class.java).map{(it as Map<*,*>).entries.associate{entry->entry.key.toString() to entry.value}}
    fun encode(value:Any?)=json.writeValueAsString(value)
    fun instant(value:Any?):LocalDateTime = try { LocalDateTime.ofInstant(OffsetDateTime.parse(value.toString()).toInstant(),ZoneOffset.UTC) } catch(e:Exception){JobRules.fail("时间须包含时区",400)}
    val tables=setOf("hr_screening_evolution_config","hr_screening_evolution_run","hr_screening_evolution_case","hr_screening_evolution_run_case","hr_screening_evolution_probe","hr_ai_digest_settings","hr_ai_digest_source","hr_ai_digest_candidate","hr_ai_digest","hr_ai_digest_item","hr_ai_digest_recipient","hr_meeting_arrangement_send","hr_meeting_arrangement_delivery","hr_meeting_copy_calendar","hr_interviewer_job","hr_interviewer_job_migration","hr_resume_share","hr_interview_participant_invitation","hr_interview_evaluation_summary","hr_interview_question_workspace","hr_interview_question_draft","hr_interview_question_batch","hr_interview_question_bank","hr_interview_question_revision","hr_interview_interest","hr_evaluation_copy","hr_rtc_session","hr_rtc_participant","hr_rtc_presence","hr_rtc_capture_task","hr_rtc_transcription_job","hr_rtc_transcript_segment","hr_rtc_transcript_revision","hr_rtc_event","hr_sms_configuration","hr_mail_connection","hr_mail_credential","hr_mail_message","hr_mail_part","hr_mail_event","hr_mail_file_ticket","hr_llm_credential","hr_offer_approval_round","hr_agent_model_selection","hr_offer_document_task","hr_offer_document_ticket","hr_agent_task","hr_ai_capacity_lease","hr_agent_operation","hr_offer","hr_offer_version","hr_offer_template","hr_offer_template_version","hr_interview_result","hr_meeting_task","hr_employee_scope","hr_offline_resume","hr_claim_attempt","hr_company_profile","hr_candidate_identity","hr_wechat_oauth_state","hr_schedule_proposal","hr_schedule_option","hr_calendar_sync","hr_interviewer","hr_interviewer_category","hr_interviewer_availability","hr_interviewer_exception","hr_resume_parse","hr_llm_model","hr_agent","hr_agent_version","hr_agent_step_execution","hr_job_category","hr_candidate","hr_candidate_session","hr_otp_challenge","hr_consent","hr_asset_ticket","hr_asset","hr_resume_version","hr_application","hr_application_event","hr_recruitment_policy","hr_ai_execution","hr_interview","hr_transcript","hr_appointment","hr_appointment_participant","hr_availability","hr_notification_task","hr_evaluation","hr_hiring_decision","hr_audit","hr_privacy_request")
    private val jsonColumns=setOf("categories","recipient_ids","config_snapshot","call_refs","identity_snapshot","evaluation_roster","addresses","policy_snapshot","included_rounds","excluded_rounds","provider_context","preview_payload","classification_result","rules_config","header_snapshot","rule_snapshot","transfer_manifest","role_chain","content_snapshot","model_ids","model_snapshots","confirmation_details","document_json","reconciliation","request_body","result","evaluation_details","draft_data","variables","proof_asset_ids","upload_context","stream_events","input","profile","snapshot","payload","report","questions","rubric","metadata","quality","model_snapshot","output","usage","parse_trace","base_info","job_intent","education_history","work_history","projects","skills","certificates","supplementary","other_info")
}
