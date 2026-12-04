package com.zz.platform.sd.hr.job

import com.zz.platform.sd.core.exception.ZZException

/** Pure validation and public field projection, shared by save/publish and tests. */
object JobRules {
    val fields = linkedMapOf("jobCode" to 64, "title" to 120, "departmentId" to 32,
        "location" to 1000, "locationRegions" to 30000, "headcount" to 0, "targetType" to 20, "education" to 20,
        "major" to 1000, "responsibilities" to 10000, "requirements" to 10000,
        "salaryText" to 200, "experienceText" to 500, "publicNote" to 2000,
        "internalNote" to 2000, "sortOrder" to 0, "categoryId" to 32,
        "interviewDurationMinutes" to 0, "firstInterviewMode" to 20)
    val publicFields = fields.keys - setOf("departmentId", "internalNote", "sortOrder") + setOf("departmentName","categoryName")
    val targets = setOf("campus", "social", "any")
    val educations = setOf("any", "secondary", "college", "bachelor", "master", "doctor")

    fun rejectUnknown(input: Map<String, Any?>, allowed: Set<String>) {
        if ((input.keys - allowed).isNotEmpty()) fail("请求包含不允许的字段", 400)
    }
    fun validate(input: Map<String, Any?>): Map<String, Any?> {
        rejectUnknown(input, fields.keys + setOf("id", "expectedRevision"))
        val out = linkedMapOf<String, Any?>()
        fields.forEach { (field, max) ->
            if (max > 0) {
                val raw = input[field]
                if (raw != null && raw !is String && !(field in setOf("departmentId","categoryId") && raw is Number)) fail("$field 格式不正确", 400)
                val value = raw?.toString()?.trim().orEmpty()
                if (value.length > max) fail("$field 超过长度限制", 400)
                out[field] = value
            }
        }
        if (!Regex("[A-Za-z0-9][A-Za-z0-9_-]{1,63}").matches(out["jobCode"].toString())) fail("职位编号须为2–64位字母、数字、下划线或连字符", 400)
        for (field in listOf("title", "location")) if (out[field].toString().length < 2) fail("职位名称和工作地点至少填写2个字", 400)
        for (field in listOf("responsibilities", "requirements")) if (out[field].toString().isBlank()) fail("岗位职责和任职要求不能为空", 400)
        if (out["targetType"] !in targets || out["education"] !in educations) fail("招聘对象或学历不合法", 400)
        positiveId(out["departmentId"], "招聘部门")
        out["headcount"] = input["headcount"]?.takeUnless { it.toString().isBlank() || it.toString().trim() == "若干" }?.let { integer(it, "招聘人数", 1, 9999) }
        out["sortOrder"] = integer(input["sortOrder"] ?: 0, "排序", 0, 999999)
        if(out["categoryId"].toString().isNotBlank())positiveId(out["categoryId"],"职位分类")
        val minutes=integer(input["interviewDurationMinutes"]?:30,"一般面试时长",15,180)
        if(minutes%15!=0)fail("面试时长须为15分钟的倍数",400)
        out["interviewDurationMinutes"]=minutes
        out["firstInterviewMode"]=input["firstInterviewMode"]?.toString()?.takeIf{it.isNotBlank()}?:"digital"
        if(out["firstInterviewMode"] !in setOf("digital","human"))fail("初面方式无效",400)
        return out
    }
    fun integer(value: Any?, label: String, min: Int, max: Int): Int {
        val n = value?.toString()?.toIntOrNull() ?: fail("$label 必须是整数", 400)
        if (n !in min..max) fail("$label 超出范围", 400)
        return n
    }
    fun positiveId(value: Any?, label: String = "职位ID"): Long = value?.toString()?.toLongOrNull()?.takeIf { it > 0 }
        ?: fail("$label 不合法", 400)
    fun revision(input: Map<String, Any?>): Int = integer(input["expectedRevision"], "修订号", 1, Int.MAX_VALUE - 1)
    fun checkRevision(row: Map<String, Any?>, expected: Int, subject: String = "职位") {
        if (row["revision"]?.toString()?.toIntOrNull() != expected) fail("${subject}已被修改，请重新加载后操作", 409)
    }
    fun checkPublish(row: Map<String, Any?>) {
        if (row["status"] == "published") fail("职位已发布，请先撤销发布后再操作", 409)
        if (row["categoryId"]?.toString()?.toLongOrNull()?.let { it > 0 } != true)
            fail("请先选择有效的职位分类，再发布职位", 400)
    }
    fun checkEditable(row:Map<String,Any?>) {
        if(row["status"]=="published")fail("已发布职位须先撤销发布，才能编辑或删除",409)
    }
    fun checkClose(row: Map<String, Any?>) {
        if (row["status"] != "published") fail("只有已发布的职位可以撤销发布", 409)
    }
    fun snapshot(row: Map<String, Any?>): Map<String, Any?> = publicFields.associateWith { row[it] } + mapOf(
        "categoryName" to (row["categoryName"]?:"待分类"),
        "interviewDurationMinutes" to (row["interviewDurationMinutes"]?:30),
        "firstInterviewMode" to (row["firstInterviewMode"]?:"digital"))
    fun fail(message: String, code: Int = 400): Nothing = throw ZZException(code = code, message = message)
}
