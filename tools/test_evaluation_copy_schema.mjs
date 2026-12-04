/** Isolated PostgreSQL WASM validation; PGLITE_MODULE points to the existing validation package. */
import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
const {PGlite}=await import(process.env.PGLITE_MODULE||'@electric-sql/pglite')
const db=new PGlite()
try{
 await db.exec('create table hr_application(id bigint primary key);create table hr_evaluation(id bigint primary key);insert into hr_application values(1);insert into hr_evaluation values(11),(12)')
 const ddl=await fs.readFile(new URL('../src/main/resources/db/evaluation_copy_schema.sql',import.meta.url),'utf8')
 await db.exec(ddl);await db.exec(ddl)
 assert.equal((await db.query("select count(*)::int as n from information_schema.columns where table_name='hr_evaluation_copy' and column_name in ('id','founder','founder_name','found_time','updater','updater_name','update_time')")).rows[0].n,7)
 const audit="founder,founder_name,found_time,updater,updater_name,update_time,actor_type"
 const stamp="9,'synthetic',now(),9,'synthetic',now(),'employee'"
 const insert=(id,evaluation,person,tenant='zz')=>db.query(`insert into hr_evaluation_copy(id,tenant_id,application_id,evaluation_id,application_record_id,recipient_id,recipient_name,${audit}) values($1,$2,'hr',$3,1,$4,'synthetic',${stamp})`,[id,tenant,evaluation,person])
 await insert(1,11,21)
 await assert.rejects(insert(2,11,21),/unique/i)
 await Promise.all([insert(2,11,22),insert(3,12,21),insert(4,11,21,'other')])
 assert.equal((await db.query('select count(*)::int as n from hr_evaluation_copy')).rows[0].n,4)
 await assert.rejects(insert(5,999,21),/foreign key/i)
 const own=await db.query("select id from hr_evaluation_copy where tenant_id=$1 and application_id='hr' and id=$2 and recipient_id=$3",['zz',1,22])
 assert.equal(own.rows.length,0)
 assert.equal((await db.query("select id from hr_evaluation_copy where tenant_id='zz' and id=4 and recipient_id=21")).rows.length,0)
 await db.exec('create table hr_notification_task(id bigint primary key,dedupe_key text unique not null,payload jsonb)')
 await assert.rejects(db.transaction(async tx=>{await tx.query(`insert into hr_evaluation_copy(id,tenant_id,application_id,evaluation_id,application_record_id,recipient_id,recipient_name,${audit}) values(5,'zz','hr',12,1,23,'synthetic',${stamp})`);await tx.query("insert into hr_notification_task values(1,'copy:12:23','{}')");throw new Error('evaluation publication failed')}),/publication failed/)
 assert.equal((await db.query('select id from hr_evaluation_copy where id=5')).rows.length,0)
 assert.equal((await db.query('select id from hr_notification_task')).rows.length,0)
 await db.exec("insert into hr_notification_task values(1,'copy:11:21','{}')")
 await assert.rejects(db.exec("insert into hr_notification_task values(2,'copy:11:21','{}')"),/unique/i)
 // Roleless, partial-grant and disabled-role employees qualify by active membership.
 await db.exec(`create table zz_user(id bigint primary key,name text,code text,status int);
 create table zz_tenant_application_user(user_id bigint,tenant_id text,application_id text);
 insert into zz_user values(21,'a roleless','a',1),(22,'b partial reader','b',1),(23,'c disabled employee','c',0),(24,'d disabled role','d',1),(25,'e other tenant','e',1),(26,'f other application','f',1),(27,'g no membership','g',1);
 insert into zz_tenant_application_user values(21,'zz','hr'),(21,'zz','hr'),(22,'zz','hr'),(23,'zz','hr'),(24,'zz','hr'),(25,'other','hr'),(26,'zz','other');`)
 const service=await fs.readFile(new URL('../src/main/kotlin/com/zz/platform/sd/hr/recruitment/EvaluationCopies.kt',import.meta.url),'utf8')
 const recipientSql=service.match(/return RecruitmentDb\.query\(getSysDb\(\),"([^"]+)"/)[1]
 let parameter=0
 const eligible=await db.query(recipientSql.replace(/\?/g,()=>`$${++parameter}`),['zz','hr'])
 assert.deepEqual(eligible.rows.map(row=>Number(row.id)),[21,22,24])
 await db.exec("insert into zz_user select n,'bulk employee '||n,n::text,1 from generate_series(100,2200) n;insert into zz_tenant_application_user select id,'zz','hr' from zz_user where id>=100")
 parameter=0
 const allEmployees=await db.query(recipientSql.replace(/\?/g,()=>`$${++parameter}`),['zz','hr'])
 assert.equal(allEmployees.rows.length,2104,'all active employees remain selectable beyond the old 2000-row cap')
 console.log('Evaluation copy PostgreSQL checks passed: idempotent DDL, audit fields, per-evaluation recipient uniqueness, tenant isolation, foreign keys, transaction rollback, notification dedupe.')
}finally{await db.close()}
