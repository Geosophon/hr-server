package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.interviewer.InterviewQuestionRules as Rules
import kotlin.test.*

class InterviewQuestionRulesTest {
    private val job=mapOf("id" to "99","title" to "后端工程师","versionId" to "100")
    private fun question(id:String="one",text:String="如何排查慢查询",seconds:Int=120)=Rules.question(mapOf("text" to text,"reference" to "检查执行计划、索引和锁等待","dimension" to "professional","seconds" to seconds,"job" to mapOf("id" to "other")),job,"medium",id)
    @Test fun `every question uses trusted job instead of editor or model provenance`() {
        val q=question();assertEquals(job,q["job"]);assertEquals("medium",q["difficulty"])
        assertNotEquals(Rules.fingerprint(q),Rules.fingerprint(q+("job" to (job+("id" to "101")))))
    }
    @Test fun `generated contract supports exact human count without changing digital limits`() {
        val config=Rules.config(mapOf("count" to 10,"difficulty" to "hard"),30)
        val output=mapOf("questions" to (1..10).map{question(text="题目$it")})
        val result=Rules.generated(output,config,job,30,"batch")
        assertEquals("hard",result.first()["difficulty"]);assertEquals(10,result.size);assertEquals("batch-1",result.first()["id"])
        assertFailsWith<ZZException>{Rules.generated(output,config+("count" to 9),job,30,"batch")}
    }
    @Test fun `short interviews impossible counts missing answers and invalid dimensions fail`() {
        assertFailsWith<ZZException>{Rules.config(mapOf("count" to 8),1)}
        assertFailsWith<ZZException>{Rules.question(question()+("reference" to ""),job,"medium","one")}
        assertFailsWith<ZZException>{Rules.question(question()+("dimension" to "invented"),job,"medium","one")}
        assertFailsWith<ZZException>{question(seconds=1801)}
    }
    @Test fun `final selection preserves requested order and enforces ownership duplicates and time`() {
        val rows=listOf(question("one"),question("two","如何设计事务"))
        assertEquals(listOf("two","one"),Rules.selected(rows,listOf("two","one"),30).map{it["id"]})
        for(ids in listOf(emptyList(),listOf("unknown"),listOf("one","one")))assertFailsWith<ZZException>{Rules.selected(rows,ids,30)}
        assertFailsWith<ZZException>{Rules.selected(rows,listOf("one","two"),3)}
        assertFailsWith<ZZException>{Rules.selected(listOf(question("one"),question("two")),listOf("one","two"),30)}
    }
    @Test fun `fingerprint normalizes line endings but never merges different answers`() {
        val q=question();assertEquals(Rules.fingerprint(q),Rules.fingerprint(q+("text" to " ${q["text"]}\r\n ")))
        assertNotEquals(Rules.fingerprint(q),Rules.fingerprint(q+("reference" to "另一种答案")))
    }
}
