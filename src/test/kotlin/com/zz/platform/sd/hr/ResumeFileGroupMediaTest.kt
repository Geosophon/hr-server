package com.zz.platform.sd.hr.recruitment

import kotlin.test.*

class ResumeFileGroupMediaTest {
    private fun file(name:String)=mapOf<String,Any?>("fileName" to name,"mimeType" to "image/png") to byteArrayOf(1)
    @Test fun `mixed files retain order and all text and images with unique evidence identifiers`() {
        val inspected=mutableListOf<String>()
        val result=ResumeFileGroupMedia.prepare(listOf(file("a.pdf"),file("b.jpg"),file("c.docx"))){ext,_->
            inspected+=ext
            mapOf("state" to "ready","textAvailable" to true,"textBlocks" to listOf(mapOf("id" to "p1","text" to ext)))
        }
        assertNull(result.reason)
        assertEquals(listOf("pdf","docx"),inspected)
        assertEquals(listOf("a.pdf","b.jpg","c.docx"),(result.input["pages"] as List<*>).map{(it as Map<*,*>)["fileName"]})
        assertEquals(listOf("p1","p2"),(result.input["textBlocks"] as List<*>).map{(it as Map<*,*>)["id"]})
        assertEquals(1,result.images.size)
    }
    @Test fun `scanned PDF pages join the image sequence and an unreadable word prevents partial parsing`() {
        val result=ResumeFileGroupMedia.prepare(listOf(file("scan.pdf"),file("image.png"))){ext,_->
            if(ext=="pdf")mapOf("state" to "ready","textAvailable" to false)
            else mapOf("state" to "ready","images" to listOf(mapOf("data" to "AQ==","mimeType" to "image/jpeg")))
        }
        assertNull(result.reason);assertEquals(2,result.images.size)
        val failed=ResumeFileGroupMedia.prepare(listOf(file("image.png"),file("old.doc"))){_,_->ResumeDocumentWorker.manual("LEGACY_WORD_CONVERTER_REQUIRED")}
        assertEquals("LEGACY_WORD_CONVERTER_REQUIRED",failed.reason)
        assertTrue(failed.input.isEmpty())
    }
    @Test fun `aggregate text and logical page limits require manual review`() {
        val text=ResumeFileGroupMedia.prepare(listOf(file("a.docx"),file("b.docx"))){_,_->mapOf("state" to "ready","textAvailable" to true,"textBlocks" to listOf(mapOf("text" to "x".repeat(31000))))}
        assertEquals("TEXT_LIMIT",text.reason)
        val pages=ResumeFileGroupMedia.prepare(List(31){file("$it.png")}){_,_->error("images do not need extraction")}
        assertEquals("PAGE_LIMIT",pages.reason)
    }
    @Test fun `a PDF requiring images never contributes an available but misleading text layer`() {
        val inspected=mutableListOf<String>()
        val result=ResumeFileGroupMedia.prepare(listOf(file("watermarked.pdf"))){ext,_->
            inspected+=ext
            if(ext=="pdf")mapOf("state" to "ready","textAvailable" to true,"requiresImages" to true,"textBlocks" to listOf(mapOf("text" to "watermark")))
            else mapOf("state" to "ready","images" to listOf(mapOf("data" to "AQ==","mimeType" to "image/jpeg")))
        }
        assertNull(result.reason);assertEquals(listOf("pdf","pdf-images"),inspected)
        assertEquals(1,result.images.size);assertTrue((result.input["textBlocks"] as List<*>).isEmpty())
    }

    @Test fun `forced PDF rendering skips text extraction while preserving the other files and page order`() {
        val inspected=mutableListOf<String>()
        val result=ResumeFileGroupMedia.prepare(listOf(file("first.png"),file("resume.pdf"),file("last.docx")),forcePdfImages=true){extension,_->
            inspected+=extension
            when(extension){
                "pdf-images"->mapOf("state" to "ready","images" to listOf("Ag==","Aw==").map{mapOf("data" to it,"mimeType" to "image/jpeg")})
                "docx"->mapOf("state" to "ready","textAvailable" to true,"textBlocks" to listOf(mapOf("text" to "Word text")))
                else->error("Unexpected extraction: $extension")
            }
        }
        assertNull(result.reason)
        assertEquals(listOf("pdf-images","docx"),inspected)
        assertEquals(3,result.images.size)
        val pages=(result.input["pages"] as List<*>).map{it as Map<*,*>}
        assertEquals(listOf("first.png","resume.pdf","resume.pdf","last.docx"),pages.map{it["fileName"]})
        assertEquals(listOf(1,2,3,null),pages.map{it["imageIndex"]})
        assertEquals(listOf(mapOf("id" to "p1","page" to 4,"fileName" to "last.docx","text" to "Word text")),result.input["textBlocks"])
    }

}
