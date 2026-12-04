package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.DatasourceContainer
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import java.sql.DriverManager
import java.util.UUID

/** Per-JVM test routing only. A live dev worker cannot see these synthetic queues or preferences. */
class IsolatedRecruitmentFixture:AutoCloseable {
    private val schema="hr_confirm_it_"+UUID.randomUUID().toString().replace("-","")
    private val databaseId=schema
    private val original:Map<String,Any?>
    init {
        RecruitmentDb.db()
        original=requireNotNull(DatasourceContainer.getConfig("zz","hr")).toMap()
        // Platform account can create its own test schema; business account cannot CREATE on the database.
        // This grant exists only on this new disposable schema, never on any existing application or platform resources.
        RecruitmentDb.execute(getSysDb(),"create schema $schema",emptyList())
        try{
        RecruitmentDb.execute(getSysDb(),"grant usage,create on schema $schema to hr",emptyList())
        connection().use{db->
            db.autoCommit=false
            try{
                db.createStatement().use{it.execute("set local search_path to $schema")}
                val tables=db.prepareStatement("select table_name from information_schema.tables where table_schema='hr' and table_type='BASE TABLE' order by table_name").use{statement->statement.executeQuery().use{rows->buildList{while(rows.next())add(rows.getString(1))}}}
                for(table in tables){require(Regex("hr_[a-z0-9_]+").matches(table));db.createStatement().use{it.execute("create table $schema.$table (like hr.$table including all)")}}
                // Only immutable/configuration inputs, never applicants, schedules, profiles, queues or employee grants.
                for(table in listOf("hr_job_category","hr_recruitment_policy"))if(table in tables)db.createStatement().use{it.execute("insert into $schema.$table select * from hr.$table")}
                // LIKE includes checks and indexes, but PostgreSQL does not copy foreign keys.
                val foreignKeys=db.prepareStatement("select t.relname,c.conname,pg_get_constraintdef(c.oid) from pg_constraint c join pg_class t on t.oid=c.conrelid join pg_namespace n on n.oid=t.relnamespace where n.nspname='hr' and c.contype='f'").use{statement->statement.executeQuery().use{rows->buildList{while(rows.next())add(Triple(rows.getString(1),rows.getString(2),rows.getString(3)))}}}
                for((table,name,definition) in foreignKeys){require(Regex("[a-z0-9_]+").matches(name));val isolated=definition.replace(Regex("\\bhr\\."),"$schema.");db.createStatement().use{it.execute("alter table $schema.$table add constraint $name $isolated")}}
                db.prepareStatement("select view_definition from information_schema.views where table_schema='hr' and table_name='hr_interview_schedule'").use{statement->statement.executeQuery().use{rows->check(rows.next());val definition=rows.getString(1).replace(Regex("\\bhr\\."),"$schema.");db.createStatement().use{it.execute("create view $schema.hr_interview_schedule as $definition")}}}
                // Add the feature schema only inside this disposable schema; never migrate the shared hr schema.
                val interviewerSchema=requireNotNull(javaClass.getResourceAsStream("/db/interviewer_schema.sql")).bufferedReader().use{it.readText()}
                db.createStatement().use{it.execute(interviewerSchema)}
                val dispatchSchema=requireNotNull(javaClass.getResourceAsStream("/db/meeting_dispatch_schema.sql")).bufferedReader().use{it.readText()}
                db.createStatement().use{it.execute(dispatchSchema)}
                val offlineRecommendationSchema=requireNotNull(javaClass.getResourceAsStream("/db/offline_recommendation_schema.sql")).bufferedReader().use{it.readText()}
                db.createStatement().use{it.execute(offlineRecommendationSchema)}
                val arrangementSchema=requireNotNull(javaClass.getResourceAsStream("/db/meeting_arrangement_schema.sql")).bufferedReader().use{it.readText()}
                db.createStatement().use{it.execute(arrangementSchema)}
                val participantsSchema=requireNotNull(javaClass.getResourceAsStream("/db/interview_participants_schema.sql")).bufferedReader().use{it.readText()}
                db.createStatement().use{it.execute(participantsSchema)}
                db.createStatement().use{it.execute(requireNotNull(javaClass.getResourceAsStream("/db/meeting_arrangement_dispatch_schema.sql")).bufferedReader().use{r->r.readText()})}
                db.commit()
            }catch(e:Exception){db.rollback();throw e}
        }
        val url=original["url"].toString()
        val isolatedUrl=if(Regex("[?&]currentSchema=").containsMatchIn(url))url.replace(Regex("currentSchema=[^&]*"),"currentSchema=$schema")else url+(if(url.contains('?'))"&"else"?")+"currentSchema=$schema"
        DatasourceContainer.putConfig("zz","hr",original+mapOf("databaseId" to databaseId,"url" to isolatedUrl,"initialSize" to 1,"minIdle" to 1,"maxActive" to 8))
        val actual=RecruitmentDb.query("select current_schema() as schema").single()["schema"]
        check(actual==schema){"Isolated datasource must not fall back to the business schema"}
        }catch(e:Exception){close();throw e}
    }
    private fun connection()=DriverManager.getConnection(original["url"].toString(),original["username"].toString(),original["password"].toString())
    override fun close() {
        DatasourceContainer.putConfig("zz","hr",original)
        (DatasourceContainer.getDatasource(databaseId) as? com.alibaba.druid.pool.DruidDataSource)?.close()
        RecruitmentDb.execute(getSysDb(),"drop schema $schema cascade",emptyList())
        check(RecruitmentDb.query(getSysDb(),"select nspname from pg_namespace where nspname=?",listOf(schema)).isEmpty()){"Disposable test schema was not removed"}
    }
}
