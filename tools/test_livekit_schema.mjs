/** Isolated PostgreSQL WASM verification. Set PGLITE_MODULE to the pinned validation package path. */
import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
const {PGlite}=await import(process.env.PGLITE_MODULE||'@electric-sql/pglite')
const db=new PGlite()
try{
 await db.exec('create table hr_appointment(id bigint primary key); create table hr_asset(id bigint primary key); create table hr_consent(id bigint primary key)')
 const ddl=await fs.readFile(new URL('../src/main/resources/db/livekit_schema.sql',import.meta.url),'utf8')
 await db.exec(ddl);await db.exec(ddl)
 const tables=await db.query("select table_name,count(*)::int as n from information_schema.columns where table_name like 'hr_rtc_%' and column_name in ('id','founder','founder_name','found_time','updater','updater_name','update_time') group by table_name")
 assert.equal(tables.rows.length,8);assert.ok(tables.rows.every(t=>t.n===7))
 await db.exec('insert into hr_appointment values(1)')
 const audit="tenant_id,application_id,founder,founder_name,found_time,updater,updater_name,update_time,actor_type"
 const values="'zz','hr',0,'synthetic',current_timestamp,0,'synthetic',current_timestamp,'system'"
 async function session(id,generation,state){await db.query(`insert into hr_rtc_session(id,${audit},appointment_id,generation,room_name,state,host_id,policy_id,policy_snapshot,expires_at) values($1,${values},1,$2,$3,$4,9,1,'{}',current_timestamp+interval '1 day')`,[id,generation,'opaque-'+generation,state])}
 await session(1,'one','prepared')
 await assert.rejects(session(2,'two','prepared'),/unique/i)
 await db.exec("update hr_rtc_session set state='ending' where id=1")
 await session(2,'two','prepared')
 assert.equal((await db.query("select count(*)::int as n from hr_rtc_session where state in ('prepared','open','active')")).rows[0].n,1)
 await db.exec(`insert into hr_rtc_participant(id,${audit},session_id,participant_kind,participant_id,identity,state,device_generation) values(1,${values},2,'candidate',1,'opaque-person','admitted',1)`)
 await db.exec(`insert into hr_rtc_capture_task(id,${audit},session_id,sequence_no,due_at,expires_at,device_generation) values(1,${values},2,1,current_timestamp,current_timestamp+interval '1 minute',1)`)
 await assert.rejects(db.exec(`insert into hr_rtc_capture_task(id,${audit},session_id,sequence_no,due_at,expires_at,device_generation) values(2,${values},2,1,current_timestamp,current_timestamp+interval '1 minute',1)`),/unique/i)
 await db.exec(`insert into hr_rtc_transcription_job(id,${audit},session_id,state,worker_id,fence,lease_until) values(1,${values},2,'running','worker-new',2,current_timestamp+interval '1 minute')`)
 const fenced=await db.query("select id from hr_rtc_transcription_job where id=1 and fence=1 and worker_id='worker-old' and lease_until>current_timestamp")
 assert.equal(fenced.rows.length,0)
 await db.exec(`insert into hr_rtc_transcript_segment(id,${audit},session_id,job_id,participant_identity,speaker_kind,segment_key,revision,start_ms,end_ms,content,is_final,cursor_no) values(1,${values},2,1,'opaque-person','candidate','one',1,0,500,'synthetic words',true,100)`)
 await db.exec("update hr_rtc_participant set identity='opaque-new-device' where id=1")
 assert.equal((await db.query('select speaker_kind from hr_rtc_transcript_segment where id=1')).rows[0].speaker_kind,'candidate')
 await db.exec("update hr_rtc_transcript_segment set content='revised words',revision=2,cursor_no=200 where id=1")
 const updates=await db.query('select content from hr_rtc_transcript_segment where session_id=2 and cursor_no>100')
 assert.equal(updates.rows[0].content,'revised words')
 await db.exec(`insert into hr_rtc_event(id,${audit},event_key,kind,payload,expires_at) values(1,${values},'nonce-unique','nonce','{}',current_timestamp+interval '1 minute')`)
 await assert.rejects(db.exec(`insert into hr_rtc_event(id,${audit},event_key,kind,payload,expires_at) values(2,${values},'nonce-unique','nonce','{}',current_timestamp+interval '1 minute')`),/unique/i)
 assert.equal((await db.query("select count(*)::int as n from information_schema.columns where table_name like 'hr_rtc_%' and data_type='bytea'")).rows[0].n,0)
 console.log('PostgreSQL schema checks passed: additive/idempotent DDL, audit fields, active session replacement, capture dedupe, worker fencing, speaker continuity, update cursor and nonce dedupe; no audio byte columns.')
}finally{await db.close()}
