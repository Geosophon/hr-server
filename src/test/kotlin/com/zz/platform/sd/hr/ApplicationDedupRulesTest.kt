package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.ApplicationDedup
import com.zz.platform.sd.hr.recruitment.ResumeChecksums
import java.time.LocalDateTime
import kotlin.test.*

class ApplicationDedupRulesTest {
    @Test fun `identical files short circuit personnel checks`() {
        var calls=0
        val error=assertFailsWith<ZZException>{ApplicationDedup.check({true},{calls++;true})}
        assertEquals(409,error.code);assertEquals(ResumeChecksums.duplicateMessage,error.message);assertEquals(0,calls)
        assertEquals(ApplicationDedup.personMessage,assertFailsWith<ZZException>{ApplicationDedup.check({false},{true})}.message)
        ApplicationDedup.check({false},{false})
    }
    @Test fun `phone comparison normalizes checked contacts only`() {
        assertEquals("13900000001",ApplicationDedup.phone(" +86 (139) 0000-0001 "))
        assertEquals("13900000001",ApplicationDedup.phone("008613900000001"))
        assertNull(ApplicationDedup.phone("同名"));assertNull(ApplicationDedup.phone(""))
        assertNull(ApplicationDedup.confirmedPhone(mapOf("contactStatus" to "model_extracted","contactPhone" to "13900000001")))
        for(status in listOf("self_confirmed","hr_checked"))assertEquals("13900000001",ApplicationDedup.confirmedPhone(mapOf("contactStatus" to status,"contactPhone" to "13900000001")))
    }
    @Test fun `rolling year preserves time and handles leap day`() {
        assertEquals(LocalDateTime.parse("2023-02-28T12:34:56"),ApplicationDedup.windowStart(LocalDateTime.parse("2024-02-29T12:34:56")))
        assertEquals(LocalDateTime.parse("2025-10-26T01:02:03"),ApplicationDedup.windowStart(LocalDateTime.parse("2026-10-26T01:02:03")))
    }
}
