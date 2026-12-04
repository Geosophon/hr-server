package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.ResumePreviewFiles
import com.zz.platform.sd.core.exception.ZZException
import kotlin.test.*
import org.junit.jupiter.api.Test

class ResumePreviewFilesTest {
    private val files=listOf(mapOf<String,Any?>("assetId" to "101"),mapOf<String,Any?>("assetId" to "102"))
    @Test fun selectsTaskFileAndImagePages(){
        assertEquals(101L,ResumePreviewFiles.select(101L,files,null))
        assertEquals(101L,ResumePreviewFiles.select(101L,files,"101"))
        assertEquals(102L,ResumePreviewFiles.select(101L,files,"102"))
    }
    @Test fun rejectsOtherResumesAndInvalidIds(){
        assertEquals(403,assertFailsWith<ZZException>{ResumePreviewFiles.select(101L,files,"103")}.code)
        assertEquals(400,assertFailsWith<ZZException>{ResumePreviewFiles.select(101L,files,"0")}.code)
        assertEquals(403,assertFailsWith<ZZException>{ResumePreviewFiles.select(101L,emptyList(),"102")}.code)
    }
    @Test fun keepsLargeIdentifiersExact(){
        val id="9007199254740993"
        assertEquals(id.toLong(),ResumePreviewFiles.select(101L,listOf(mapOf("assetId" to id)),id))
    }
}
