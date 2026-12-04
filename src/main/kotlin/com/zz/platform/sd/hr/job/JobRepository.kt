package com.zz.platform.sd.hr.job

import com.fasterxml.jackson.databind.ObjectMapper
import com.zz.platform.sd.core.db.configs
import com.zz.platform.sd.core.db.getDb
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.db.transaction
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.logging.FailureLog
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component
import org.noear.solon.cloud.CloudClient
import java.sql.SQLException
import java.time.LocalDateTime
import com.zz.platform.sd.hr.settings.CategoryService

@Component
class JobRepository(private val categories:CategoryService,private val regions:JobRegionService) {
    private val json = ObjectMapper()
    private fun database() = getDb(tenantId = JobAccess.TENANT, applicationId = JobAccess.APPLICATION)
    private val scope get() = listOf(JobAccess.TENANT, JobAccess.APPLICATION)
    private fun query(db: AnylineService<*>, sql: String, values: List<Any?> = emptyList()): List<Map<String, Any?>> =
        try { db.selects(sql, configs { params(*values.toTypedArray()) }).map { row ->
            row.entries.associate { (key, value) ->
                val camel = Regex("_([a-z])").replace(key.lowercase()) { it.groupValues[1].uppercase() }
                camel to when (value) { is Long -> value.toString(); is java.sql.Timestamp -> value.toLocalDateTime().toString(); else -> value }
            }
        } } catch (e: Exception) {
            FailureLog.error("job.query.failed",e)
            throw ZZException(500,"职位数据暂时无法读取，请稍后重试",FailureLog.safeCause(e))
        }
    private fun execute(db: AnylineService<*>, sql: String, values: List<Any?>) = db.execute(1, sql, listOf(values))
    private fun <T> transaction(block: (AnylineService<*>) -> T): T {
        val db = database()
        try { return db.transaction { block(db) } }
        catch (e: RuntimeException) {
            val causes = generateSequence<Throwable>(e) { it.cause }.toList()
            causes.filterIsInstance<ZZException>().firstOrNull()?.let { throw it }
            if (causes.filterIsInstance<SQLException>().any { it.sqlState == "23505" }) JobRules.fail("职位编号已存在，请更换编号", 409)
            // Do not leak SQL, connection properties or draft contents to public callers.
            FailureLog.error("job.transaction.failed",e)
            throw ZZException(500,"职位操作失败，请稍后重试",FailureLog.safeCause(e))
        }
    }
    private val jobColumns = (JobRules.fields.keys + setOf("id","tenantId","applicationId","departmentName","categoryName","status","revision","versionNo","publishedVersionId","publishedRevision","publishedAt","closedAt","founder","founderName","foundTime","updater","updaterName","updateTime")).joinToString { snake(it) }
    private fun job(db: AnylineService<*>, id: Long, lock: Boolean = false): Map<String, Any?> =
        query(db, "select " + jobColumns + " from hr_job where tenant_id=? and application_id=? and archived=false and id=?" + if (lock) " for update" else "", scope + id).firstOrNull()
            ?: JobRules.fail("职位不存在", 404)
    fun detail(id: Long) = job(database(), id)
    fun departments(): List<Map<String, Any?>> = query(getSysDb(), "select id,name from zz_organization where tenant_id=? and status=1 order by sort_no,id limit 2000", listOf(JobAccess.TENANT))
    private fun department(id: String): String = query(getSysDb(), "select name from zz_organization where tenant_id=? and id=? and status=1",listOf(JobAccess.TENANT,JobRules.positiveId(id,"招聘部门"))).firstOrNull()?.get("name")?.toString()
        ?: JobRules.fail("招聘部门不存在或已停用", 400)
    private fun snake(field: String) = field.replace(Regex("[A-Z]")) { "_" + it.value.lowercase() }

    fun save(input: Map<String, Any?>, actor: JobAccess.Actor): Map<String, Any?> {
        val employee=com.zz.platform.sd.hr.recruitment.RecruitmentDb.Actor(actor.id,actor.name,"employee")
        com.zz.platform.sd.hr.security.HrAccess.requireEmployee(employee)
        val draft = JobRules.validate(input).toMutableMap()
        val (locationRegions,location)=JobLocations.normalize(draft["locationRegions"].toString(),regions.regions())
        draft["locationRegions"]=locationRegions
        if(location.isNotBlank())draft["location"]=location
        draft["departmentName"] = department(draft["departmentId"].toString())
        draft["departmentId"] = JobRules.positiveId(draft["departmentId"], "招聘部门")
        draft["categoryId"]=draft["categoryId"]?.toString()?.takeIf{it.isNotBlank()}?.let{JobRules.positiveId(it,"职位分类")}
        return transaction { db ->
            categories.lock(db)
            draft["categoryName"]=draft["categoryId"]?.let{categories.jobCategory(db,it as Long)}?:"待分类"
            val id = input["id"]?.let { JobRules.positiveId(it) }
            val duplicate = query(db, "select id from hr_job where tenant_id=? and application_id=? and job_code=?", scope + draft["jobCode"]).firstOrNull()
            if (duplicate != null && duplicate["id"].toString() != id?.toString()) JobRules.fail("职位编号已存在，请更换编号", 409)
            val now = LocalDateTime.now()
            if (id == null) {
                if (input["expectedRevision"] != null) JobRules.fail("新增职位不需要修订号", 400)
                val newId = CloudClient.id().generate()
                val record = linkedMapOf<String, Any?>("id" to newId, "tenant_id" to JobAccess.TENANT, "application_id" to JobAccess.APPLICATION)
                draft.forEach { (key,value) -> record[snake(key)] = value }
                record.putAll(mapOf("status" to "draft", "revision" to 1, "version_no" to 0,
                    "founder" to actor.id, "founder_name" to actor.name, "found_time" to now,
                    "updater" to actor.id, "updater_name" to actor.name, "update_time" to now))
                execute(db, "insert into hr_job (${record.keys.joinToString()}) values (${record.keys.joinToString { "?" }})", record.values.toList())
                job(db, newId)
            } else {
                val old = job(db, id, true); JobRules.checkRevision(old, JobRules.revision(input))
                JobRules.checkEditable(old)
                if (draft["jobCode"] != old["jobCode"]) JobRules.fail("已建立的职位编号不可修改", 400)
                val sql = "update hr_job set " + draft.keys.joinToString { snake(it) + "=?" } + ",revision=revision+1,updater=?,updater_name=?,update_time=? where tenant_id=? and application_id=? and id=?"
                execute(db, sql, draft.values.toList() + listOf(actor.id, actor.name, now) + scope + id)
                job(db,id)
            }
        }
    }
    fun publish(id: Long, expected: Int, actor: JobAccess.Actor): Map<String, Any?> = transaction { db ->
        com.zz.platform.sd.hr.security.HrAccess.requireEmployee(com.zz.platform.sd.hr.recruitment.RecruitmentDb.Actor(actor.id,actor.name,"employee"))
        categories.lock(db)
        val row = job(db,id,true); JobRules.checkRevision(row,expected); JobRules.checkPublish(row)
        JobRules.validate(JobRules.fields.keys.associateWith { row[it] })
        department(row["departmentId"].toString())
        val categoryName=categories.jobCategory(db,JobRules.positiveId(row["categoryId"],"职位分类"))
        val version = row["versionNo"].toString().toInt() + 1
        val versionId = CloudClient.id().generate(); val now = LocalDateTime.now()
        val snapshot = json.writeValueAsString(JobRules.snapshot(row+("categoryName" to categoryName)))
        execute(db, "insert into hr_job_version (id,tenant_id,application_id,job_id,version_no,source_revision,sort_order,snapshot,published_at,founder,founder_name,found_time,updater,updater_name,update_time) values (?,?,?,?,?,?,?,cast(? as jsonb),?,?,?,?,?,?,?)",
            listOf(versionId) + scope + listOf(id,version,expected,row["sortOrder"],snapshot,now,actor.id,actor.name,now,actor.id,actor.name,now))
        execute(db, "update hr_job set status='published',category_name=?,published_version_id=?,version_no=?,published_revision=revision+1,revision=revision+1,published_at=?,closed_at=null,updater=?,updater_name=?,update_time=? where tenant_id=? and application_id=? and id=?",
            listOf(categoryName,versionId,version,now,actor.id,actor.name,now) + scope + id)
        job(db,id)
    }
    fun close(id: Long, expected: Int, actor: JobAccess.Actor): Map<String, Any?> = transaction { db ->
        com.zz.platform.sd.hr.security.HrAccess.requireEmployee(com.zz.platform.sd.hr.recruitment.RecruitmentDb.Actor(actor.id,actor.name,"employee"))
        val row=job(db,id,true);JobRules.checkRevision(row,expected);JobRules.checkClose(row)
        val now=LocalDateTime.now()
        execute(db,"update hr_job set status='closed',revision=revision+1,closed_at=?,updater=?,updater_name=?,update_time=? where tenant_id=? and application_id=? and id=?",
            listOf(now,actor.id,actor.name,now)+scope+id)
        job(db,id)
    }
    fun history(id: Long): List<Map<String, Any?>> {
        job(database(),id)
        return query(database(), "select id,version_no,source_revision,snapshot::text as snapshot,published_at,founder_name from hr_job_version where tenant_id=? and application_id=? and job_id=? order by version_no desc",scope+id)
            .map { it + ("snapshot" to json.readValue(it["snapshot"].toString(), Map::class.java)) }
    }
    fun delete(id:Long,expected:Int,actor:JobAccess.Actor):Map<String,Any?> = transaction{db->
        com.zz.platform.sd.hr.security.HrAccess.requireEmployee(com.zz.platform.sd.hr.recruitment.RecruitmentDb.Actor(actor.id,actor.name,"employee"))
        val row=job(db,id,true);JobRules.checkRevision(row,expected);JobRules.checkEditable(row)
        execute(db,"update hr_job set archived=true,revision=revision+1,updater=?,updater_name=?,update_time=? where tenant_id=? and application_id=? and id=?",listOf(actor.id,actor.name,LocalDateTime.now())+scope+id)
        mapOf("id" to id.toString(),"deleted" to true)
    }
    private val publicFrom = " from hr_job j join hr_job_version v on v.id=j.published_version_id and v.job_id=j.id and v.tenant_id=j.tenant_id and v.application_id=j.application_id where j.tenant_id=? and j.application_id=? and j.archived=false and j.status='published'"
    private fun publicRow(row: Map<String, Any?>, summary: Boolean): Map<String, Any?> {
        val snapshot = JobRules.snapshot(json.readValue(row["snapshot"].toString(),Map::class.java).entries.associate { it.key.toString() to it.value })
        val fields = if (summary) setOf("title","jobCode","departmentName","categoryId","categoryName","interviewDurationMinutes","firstInterviewMode","location","headcount","targetType","education","major","salaryText","experienceText") else JobRules.publicFields
        return snapshot.filterKeys { it in fields } + mapOf("id" to row["id"].toString(),"versionNo" to row["versionNo"],"publishedAt" to row["publishedAt"])
    }
    fun publicList(input: Map<String, Any?>): Map<String, Any?> {
        JobRules.rejectUnknown(input,setOf("page","pageSize","keyword","targetType","categoryId"))
        val page=JobRules.integer(input["page"]?:1,"页码",1,100000);val size=JobRules.integer(input["pageSize"]?:12,"每页数量",1,50)
        val keyword=input["keyword"]?.toString()?.trim().orEmpty(); if(keyword.length>120) JobRules.fail("搜索内容过长",400)
        val target=input["targetType"]?.toString().orEmpty();if(target.isNotEmpty() && target !in JobRules.targets) JobRules.fail("招聘对象不合法",400)
        val conditions=StringBuilder();val params=scope.toMutableList<Any?>()
        if(keyword.isNotEmpty()) { conditions.append(" and (position(? in lower(v.snapshot->>'title'))>0 or position(? in lower(v.snapshot->>'location'))>0)");params.add(keyword.lowercase());params.add(keyword.lowercase()) }
        if(target.isNotEmpty()) { conditions.append(" and v.snapshot->>'targetType'=?");params.add(target) }
        input["categoryId"]?.toString()?.takeIf{it.isNotBlank()}?.let{JobRules.positiveId(it,"职位分类");conditions.append(" and v.snapshot->>'categoryId'=?");params.add(it)}
        val db=database();val count=query(db,"select count(*) as count"+publicFrom+conditions,params).first()["count"].toString().toLong()
        val rows=query(db,"select j.id,v.version_no,v.snapshot::text as snapshot,v.published_at"+publicFrom+conditions+" order by v.sort_order,v.published_at desc,j.id desc limit ? offset ?",params+listOf(size,(page-1)*size))
        val categoryOptions=query(db,"select distinct v.snapshot->>'categoryId' as value,v.snapshot->>'categoryName' as label"+publicFrom+" and v.snapshot->>'categoryId' is not null order by label limit 1000",scope)
        return mapOf("data" to rows.map { publicRow(it,true) },"categories" to categoryOptions,"pageInfo" to mapOf("page" to page,"pageSize" to size,"count" to count))
    }
    fun publicDetail(input: Map<String, Any?>): Map<String, Any?> {
        JobRules.rejectUnknown(input,setOf("id"));val id=JobRules.positiveId(input["id"])
        val row=query(database(),"select j.id,v.version_no,v.snapshot::text as snapshot,v.published_at"+publicFrom+" and j.id=?",scope+id).firstOrNull()
            ?: JobRules.fail("职位已停招或暂未开放",404)
        return publicRow(row,false)
    }
}
