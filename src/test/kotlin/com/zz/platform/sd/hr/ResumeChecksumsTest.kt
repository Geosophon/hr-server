package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.ResumeChecksums
import org.junit.jupiter.api.Test
import kotlin.test.*

class ResumeChecksumsTest {
    @Test fun `known SHA256 and case normalized input`() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",ResumeChecksums.sha256("abc".toByteArray()))
        assertEquals("a".repeat(64),ResumeChecksums.hash("A".repeat(64)))
        assertFailsWith<ZZException>{ResumeChecksums.hash("file.pdf")}
    }
    @Test fun `whole document preserves page order count and multiplicity`() {
        val a=ResumeChecksums.sha256("a".toByteArray());val b=ResumeChecksums.sha256("b".toByteArray())
        assertEquals(a,ResumeChecksums.document(listOf(a)))
        assertNotEquals(ResumeChecksums.document(listOf(a,b)),ResumeChecksums.document(listOf(b,a)))
        assertNotEquals(a,ResumeChecksums.document(listOf(a,a)))
        assertNotEquals(ResumeChecksums.document(listOf(a,b)),ResumeChecksums.document(listOf(a,b,b)))
    }
}
