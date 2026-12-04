package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.core.exception.ZZException
import org.apache.pdfbox.pdmodel.*
import org.apache.pdfbox.pdmodel.encryption.*
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class ResumeDocumentTest {
    private fun scannedPdf():ByteArray {
        val out=ByteArrayOutputStream()
        PDDocument().use{doc->
            for(color in listOf(java.awt.Color.RED,java.awt.Color.BLUE)){
                val page=PDPage();doc.addPage(page)
                PDPageContentStream(doc,page).use{content->content.setNonStrokingColor(color);content.addRect(0f,0f,page.mediaBox.width,page.mediaBox.height);content.fill()}
            }
            doc.save(out)
        };return out.toByteArray()
    }
    @Test fun `scanned PDFs use vision when file input is unavailable without changing text or native PDF routing`() {
        val scanned=mapOf<String,Any?>("textAvailable" to false)
        val text=scanned+("textAvailable" to true)
        val vision=mapOf<String,Any?>("pdfInputMode" to "text","imageInputEnabled" to true)
        assertTrue(ResumeMedia.compatible(vision,"pdf",scanned))
        assertFalse(ResumeMedia.compatible(vision+("imageInputEnabled" to false),"pdf",scanned))
        assertTrue(ResumeMedia.compatible(vision+("imageInputEnabled" to false),"pdf",text))
        assertTrue(ResumeMedia.compatible(vision+mapOf("pdfInputMode" to "file","imageInputEnabled" to false),"pdf",scanned))
        assertTrue(ResumeMedia.compatible(vision,"png",emptyMap()))
        assertFalse(ResumeMedia.compatible(vision+("imageInputEnabled" to false),"png",emptyMap()))
        assertTrue(ResumeMedia.compatible(emptyMap(),"docx",text))
    }
    @Test fun `scanned PDF conversion preserves every page in order with bounded images and rejects unreadable documents`() {
        val bytes=scannedPdf()
        assertEquals(false,ResumeDocumentWorker.read("pdf",bytes)["textAvailable"])
        assertEquals("ready",ResumeDocumentWorker.read("pdf-images",bytes)["state"])
        val rendered=ResumeDocuments().inspect("pdf-images",bytes)
        assertEquals("ready",rendered["state"],rendered["reason"].toString());assertEquals(2,rendered["pageCount"])
        val pages=rendered["images"] as List<*>;assertEquals(2,pages.size)
        for((index,raw) in pages.withIndex()){
            val page=raw as Map<*,*>;assertEquals(index+1,page["page"]);assertEquals("image/jpeg",page["mimeType"])
            val data=Base64.getDecoder().decode(page["data"].toString());assertTrue(data.size<=2*1024*1024)
            val image=javax.imageio.ImageIO.read(data.inputStream());assertTrue(image.width<=2048&&image.height<=2048);assertTrue(image.width.toLong()*image.height<=3000000)
            val pixel=java.awt.Color(image.getRGB(image.width/2,image.height/2))
            assertTrue(if(index==0)pixel.red>200&&pixel.blue<30 else pixel.blue>200&&pixel.red<30)
        }
        assertEquals("PAGE_LIMIT",ResumeDocumentWorker.read("pdf-images",pdf(31))["reason"])
        assertEquals("PDF_PASSWORD_REQUIRED",ResumeDocumentWorker.read("pdf-images",pdf(password=true))["reason"])
        assertEquals("needs_manual",ResumeDocuments().inspect("pdf-images","%PDF-invalid".toByteArray())["state"])
        val huge=ByteArrayOutputStream();PDDocument().use{doc->doc.addPage(PDPage(org.apache.pdfbox.pdmodel.common.PDRectangle(100000f,100000f)));doc.save(huge)}
        val bounded=ResumeDocumentWorker.read("pdf-images",huge.toByteArray());assertEquals("ready",bounded["state"])
    }
    @Test fun `raster body with a readable watermark must use page images instead of watermark text`() {
        val out=ByteArrayOutputStream()
        PDDocument().use{doc->
            val page=PDPage();doc.addPage(page)
            val bitmap=java.awt.image.BufferedImage(60,80,java.awt.image.BufferedImage.TYPE_INT_RGB)
            val graphics=bitmap.createGraphics();graphics.color=java.awt.Color.BLUE;graphics.fillRect(0,0,60,80);graphics.dispose()
            val image=org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory.createFromImage(doc,bitmap)
            PDPageContentStream(doc,page).use{content->
                content.drawImage(image,0f,0f,page.mediaBox.width,page.mediaBox.height)
                content.beginText();content.setFont(org.apache.pdfbox.pdmodel.font.PDType1Font(org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA),10f)
                content.newLineAtOffset(20f,30f);content.showText("79206d271029a7cb03R50tu4GFNVwom5V Oarlv LXMRJh");content.endText()
            }
            doc.save(out)
        }
        val bytes=out.toByteArray();val result=ResumeDocumentWorker.read("pdf",bytes)
        assertEquals("ready",result["state"])
        assertEquals(true,result["requiresImages"])
        assertEquals(false,result["textAvailable"],"Watermark text cannot stand in for the raster resume body")
        assertEquals("PDF_RASTER_CONTENT",result["imageReason"])
        assertEquals("ready",ResumeDocuments().inspect("pdf-images",bytes)["state"])
        val fileOnly=mapOf<String,Any?>("pdfInputMode" to "file","imageInputEnabled" to false)
        assertFalse(ResumeMedia.compatible(fileOnly,"pdf",result))
        assertTrue(ResumeMedia.compatible(fileOnly+("imageInputEnabled" to true),"pdf",result))
    }
    @Test fun `outlined body with watermark text uses images while ordinary text and small graphics remain text`() {
        fun drawing(paths:Int):ByteArray {
            val out=ByteArrayOutputStream()
            PDDocument().use{doc->
                val page=PDPage();doc.addPage(page)
                PDPageContentStream(doc,page).use{content->
                    repeat(paths){index->content.addRect((index%30)*15f,(index/30)*15f,8f,10f);content.fill()}
                    content.beginText();content.setFont(org.apache.pdfbox.pdmodel.font.PDType1Font(org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA),10f)
                    content.newLineAtOffset(20f,30f);content.showText("Synthetic resume text with a visible watermark");content.endText()
                }
                doc.save(out)
            };return out.toByteArray()
        }
        val outline=ResumeDocumentWorker.read("pdf",drawing(300))
        assertEquals(true,outline["requiresImages"]);assertEquals("PDF_OUTLINED_CONTENT",outline["imageReason"])
        assertEquals(false,outline["textAvailable"])
        val ordinary=ResumeDocumentWorker.read("pdf",drawing(3))
        assertEquals("ready",ordinary["state"]);assertEquals(true,ordinary["textAvailable"]);assertNotEquals(true,ordinary["requiresImages"])
    }
    @Test fun `openable encrypted PDFs render but opening passwords are requested explicitly`() {
        val out=ByteArrayOutputStream()
        PDDocument().use{doc->
            doc.addPage(PDPage())
            doc.protect(StandardProtectionPolicy("owner-test","",AccessPermission().apply{setCanExtractContent(false)}))
            doc.save(out)
        }
        val inspected=ResumeDocuments().inspect("pdf",out.toByteArray())
        assertEquals("ready",inspected["state"])
        assertEquals(true,inspected["requiresImages"])
        assertEquals("ready",ResumeDocuments().inspect("pdf-images",out.toByteArray())["state"])
        for(extension in listOf("pdf","pdf-images")){
            val locked=ResumeDocumentWorker.read(extension,pdf(password=true))
            assertEquals("PDF_PASSWORD_REQUIRED",locked["reason"])
            assertTrue(locked["message"].toString().contains("打开密码"))
        }
    }
    private fun pdf(pages:Int=1,password:Boolean=false):ByteArray {
        val out=ByteArrayOutputStream();PDDocument().use{doc->repeat(pages){doc.addPage(PDPage())}
            if(password)doc.protect(StandardProtectionPolicy("owner-test","user-test",AccessPermission()))
            doc.save(out)};return out.toByteArray()
    }
    private fun docx(xml:String):ByteArray {val out=ByteArrayOutputStream();ZipOutputStream(out).use{zip->zip.putNextEntry(ZipEntry("word/document.xml"));zip.write(xml.toByteArray());zip.closeEntry()};return out.toByteArray()}
    @Test fun `PDF file and screenshot use actual media parts and cannot pass text only capability`() {
        val pdf=ResumeMedia.samplePdf();val model=mapOf<String,Any?>("modelName" to "configured-model","pdfInputMode" to "file","imageInputEnabled" to true)
        val input=ResumeMedia.input("pdf",1)
        val request=LlmRules.request(model,"合成解析",input,pdf)
        val content=((request["messages"] as List<*>)[1] as Map<*,*>)["content"] as List<*>
        val file=(content[0] as Map<*,*>)["file"] as Map<*,*>
        assertEquals("file",(content[0] as Map<*,*>)["type"])
        assertTrue(Base64.getDecoder().decode(file["file_data"].toString().substringAfter(',')).copyOfRange(0,5).contentEquals("%PDF-".toByteArray()))
        assertFailsWith<ZZException>{LlmRules.request(model+("pdfInputMode" to "text"),"",input,pdf)}
        val image=ResumeMedia.sampleImage();val imageRequest=LlmRules.request(model,"",ResumeMedia.input("image",1),images=listOf(image))
        val imageContent=((imageRequest["messages"] as List<*>)[1] as Map<*,*>)["content"] as List<*>
        assertEquals("image_url",(imageContent[0] as Map<*,*>)["type"])
        assertFailsWith<ZZException>{LlmRules.request(model+("imageInputEnabled" to false),"",input,images=listOf(image))}
    }
    @Test fun `empty scanned encrypted or oversized PDFs never become fabricated text`() {
        val blank=ResumeDocumentWorker.read("pdf",pdf());assertEquals("ready",blank["state"]);assertEquals(false,blank["textAvailable"])
        assertEquals("PAGE_LIMIT",ResumeDocumentWorker.read("pdf",pdf(31))["reason"])
        assertEquals("PDF_PASSWORD_REQUIRED",ResumeDocumentWorker.read("pdf",pdf(password=true))["reason"])
        assertEquals("needs_manual",ResumeDocumentWorker.read("pdf","%PDF-invalid".toByteArray())["state"])
        assertEquals("LEGACY_WORD_CONVERTER_REQUIRED",ResumeDocumentWorker.read("doc",byteArrayOf(1))["reason"])
    }
    @Test fun `twenty MiB resumes reach document inspection and media input but larger files fail`() {
        val boundary=pdf().copyOf(20*1024*1024)
        assertEquals("ready",ResumeDocumentWorker.read("pdf",boundary)["state"])
        assertEquals("ready",ResumeDocuments().inspect("pdf",boundary)["state"])
        assertNotNull(LlmRules.PdfInput(boundary))
        assertNotNull(LlmRules.ImageInput(boundary,"image/png"))
        val oversized=boundary.copyOf(boundary.size+1)
        assertEquals("FILE_SIZE_LIMIT",ResumeDocumentWorker.read("pdf",oversized)["reason"])
        assertEquals("FILE_SIZE_LIMIT",ResumeDocuments().inspect("pdf",oversized)["reason"])
        assertFailsWith<ZZException>{LlmRules.PdfInput(oversized)}
        assertFailsWith<ZZException>{LlmRules.ImageInput(oversized,"image/png")}
    }
    @Test fun `Word text is read without resolving document XML external entities`() {
        val xml="<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:r><w:t>Synthetic phone 19900000001</w:t></w:r></w:p></w:body></w:document>"
        val result=ResumeDocuments().inspect("docx",docx(xml));assertEquals("ready",result["state"])
        assertEquals("Synthetic phone 19900000001",((result["textBlocks"] as List<*>)[0] as Map<*,*>)["text"])
        val hostile="<!DOCTYPE root [<!ENTITY injected SYSTEM 'file:///this-must-never-be-read'>]><root><t>&injected;</t></root>"
        assertEquals("needs_manual",ResumeDocumentWorker.read("docx",docx(hostile))["state"])
    }
    @Test fun `direct document evidence retains unverified quotes and rejects invented pages`() {
        val output=mapOf<String,Any?>("profile" to emptyMap<String,Any?>(),"phone" to "19900000001","email" to "","resumeText" to "Synthetic phone 19900000001","missing" to emptyList<String>(),"evidence" to mapOf("phone" to listOf(mapOf("page" to 1,"quote" to "Phone 19900000001"))))
        val input=ResumeMedia.input("pdf",1);val checked=ResumeMedia.validate(output,input)
        assertEquals(true,checked["requiresHumanReview"]);assertEquals("model_document_quote",checked["evidenceSource"])
        assertFailsWith<ZZException>{ResumeMedia.validate(output+("evidence" to mapOf("phone" to listOf(mapOf("page" to 2,"quote" to "19900000001")))),input)}
        assertFailsWith<ZZException>{ResumeMedia.validate(output+("phone" to "19900000002"),input)}
    }
    @Test fun `document categories retain page quotes and stay unconfirmed`() {
        val empty=ResumeSections.legacyNames.keys.associateWith{emptyList<Map<String,Any?>>()}
        val row=mapOf("text" to "合成课程项目","evidence" to listOf(mapOf("page" to 1,"quote" to "项目：合成课程项目")))
        val sections=empty+("projects" to listOf(row))
        val output=mapOf<String,Any?>("profile" to emptyMap<String,Any?>(),"phone" to "","email" to "","resumeText" to "项目：合成课程项目","missing" to emptyList<String>(),"evidence" to emptyMap<String,Any?>(),"sections" to sections)
        val checked=ResumeMedia.validate(output,ResumeMedia.input("image",1))
        assertEquals(sections,checked["sections"]);assertEquals(true,checked["requiresHumanReview"])
        for(badRow in listOf(row+("text" to "合成博士项目"),row+("evidence" to listOf(mapOf("page" to 2,"quote" to "合成课程项目"))),row+("evidence" to listOf("p1"))))assertFailsWith<ZZException>{ResumeMedia.validate(output+("sections" to empty+("projects" to listOf(badRow))),ResumeMedia.input("pdf",1))}
    }

    @Test fun `flat document output needs no model metadata and creates explicitly structured review text`() {
        val output=mapOf<String,Any?>("baseInfo" to mapOf("name" to "合成候选人","phone" to "19900000001","email" to ""),"jobIntent" to mapOf("position" to "开发"),"education" to listOf(mapOf("school" to "合成大学","degree" to "本科")),"workExperience" to emptyList<Any>(),"projects" to emptyList<Any>(),"skills" to listOf("SQL"),"certificates" to emptyList<Any>(),"supplementary" to emptyMap<String,Any?>())
        val checked=ResumeMedia.validate(output,ResumeMedia.input("pdf",1))
        assertEquals(output,checked.filterKeys{it in ResumeSections.names})
        assertEquals(true,checked["requiresHumanReview"]);assertEquals("model_structured_resume",checked["resumeTextSource"])
        assertTrue(checked["resumeText"].toString().contains("合成大学"));assertTrue(checked["resumeText"].toString().contains("SQL"))
        assertFailsWith<ZZException>{ResumeMedia.validate(output+("resumeText" to "额外字段"),ResumeMedia.input("pdf",1))}
        assertFailsWith<ZZException>{ResumeMedia.validate(output,ResumeMedia.input("pdf",0))}
        assertTrue(ResumeMedia.instructionsFor(AgentContracts.prompt("parse")).contains("不额外输出"))
    }

    @Test fun `automatic image parsing leaves only the invalid phone blank and keeps the record saveable`() {
        val output=mapOf(
            "baseInfo" to mapOf("name" to "合成候选人","email" to "person@example.invalid","mobile" to "无法识别"),
            "jobIntent" to mapOf("position" to "开发"),"education" to listOf(mapOf("school" to "合成大学","degree" to "本科")),
            "workExperience" to emptyList<Any>(),"projects" to emptyList<Any>(),"skills" to listOf("SQL"),"certificates" to emptyList<Any>(),"supplementary" to emptyMap<String,Any?>()
        )
        val base=output.getValue("baseInfo") as Map<*,*>
        for(invalidPhone in listOf(null,19900000001L,"138****0000","1".repeat(41))){
            val warnings=linkedSetOf<String>()
            val checked=ResumeMedia.validate(output+("baseInfo" to base+("phone" to invalidPhone)),ResumeMedia.input("image",1),warnings::add)
            val data=ResumeRecord.data(null,checked+("validationWarnings" to warnings.toList()))
            assertEquals(mapOf("name" to "合成候选人","phone" to "","email" to "person@example.invalid","mobile" to ""),data["baseInfo"])
            assertEquals("合成大学",ResumeRecord.fields(data)["school"])
            assertEquals("",ResumeRecord.storage(data)["resumePhone"])
            assertEquals(setOf("电话格式无效，已留空"),warnings)
            assertTrue(checked["resumeText"].toString().contains("合成大学"))
        }
    }

}
