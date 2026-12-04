package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.OfflineParseRecovery
import kotlin.test.*

class OfflineParseRecoveryTest {
    private val parse=mapOf("state" to "unknown","revision" to 3)
    private val input=mapOf("resolution" to "retry","confirmed" to true,"parseRevision" to 3)
    @Test fun `only an explicit choice on an interrupted current task can resolve it`() {
        for(resolution in listOf("retry","manual"))OfflineParseRecovery.validate(parse,input+("resolution" to resolution),false)
        for(change in listOf(mapOf("confirmed" to false),mapOf("confirmed" to null),mapOf("resolution" to "confirm")))assertEquals(400,assertFailsWith<ZZException>{OfflineParseRecovery.validate(parse,input+change,false)}.code)
        for(state in listOf("pending","running","needs_review","needs_manual","failed"))assertEquals(409,assertFailsWith<ZZException>{OfflineParseRecovery.validate(parse+("state" to state),input,false)}.code)
        assertEquals(409,assertFailsWith<ZZException>{OfflineParseRecovery.validate(parse,input+("parseRevision" to 2),false)}.code)
    }
    @Test fun `both recovery choices refuse an original call that is still queued or executing`() {
        for(resolution in listOf("retry","manual"))assertEquals(409,assertFailsWith<ZZException>{OfflineParseRecovery.validate(parse,input+("resolution" to resolution),true)}.code)
    }
}
