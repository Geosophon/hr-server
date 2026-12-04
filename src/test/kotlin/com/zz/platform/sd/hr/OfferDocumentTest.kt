package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.offer.*
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.rendering.PDFRenderer
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.*

class OfferDocumentTest {
    private fun text(s:String)=mapOf<String,Any?>("type" to "text","text" to s)
    private fun p(s:String)=mapOf<String,Any?>("type" to "paragraph","content" to listOf(text(s)))
    private fun doc(vararg nodes:Map<String,Any?>)=mapOf<String,Any?>("type" to "doc","content" to nodes.toList())
    @Test fun safeSchemaAndWordRunVariables(){
        val raw=doc(mapOf("type" to "paragraph","attrs" to mapOf("textAlign" to "center","onclick" to "alert(1)"),"content" to listOf(text("尊敬的 {{candi"),text("dateName}}，欢迎入职"))))
        val clean=OfferDocument.read(raw);val rendered=OfferDocument.render(clean,mapOf("candidateName" to "<张三 & 李四>"),true)
        assertEquals("尊敬的 <张三 & 李四>，欢迎入职",OfferDocument.text(rendered))
        assertTrue("&lt;张三 &amp; 李四&gt;" in OfferDocument.html(rendered));assertFalse("onclick" in RecruitmentDb.encode(clean))
        assertEquals(listOf("candidateName"),OfferDocument.variables(clean))
        assertFailsWith<ZZException>{OfferDocument.read(doc(mapOf("type" to "iframe")))}
        assertFailsWith<ZZException>{OfferDocument.read(doc(mapOf("type" to "image","attrs" to mapOf("src" to "https://example.com/tracker.png"))))}
        assertFailsWith<ZZException>{OfferDocument.read(doc(mapOf("type" to "text","text" to "invalid nesting")))}
        assertFailsWith<ZZException>{OfferDocument.read(doc(mapOf("type" to "paragraph","content" to listOf(mapOf("type" to "text","text" to "bad link","marks" to listOf(mapOf("type" to "link","attrs" to mapOf("href" to "javascript:alert(1)"))))))))}
    }
    @Test fun richDataPreservesPlainCompatibilityAndFormatting(){
        assertEquals("旧正文",OfferRules.data(mapOf("body" to "旧正文"))["body"])
        val input=mapOf("documentJson" to doc(mapOf("type" to "paragraph","content" to listOf(text("欢迎加入")+mapOf("marks" to listOf(mapOf("type" to "textStyle","attrs" to mapOf("fontSize" to "16pt","color" to "rgb(37, 99, 235)","fontFamily" to "SimSun"))))))))
        val result=OfferRules.data(input);assertEquals("欢迎加入",result["body"]);assertEquals(OfferDocument.FORMAT,result["contentFormat"])
        assertTrue("#2563eb" in OfferDocument.html(OfferDocument.read(result["documentJson"])))
        assertFailsWith<ZZException>{OfferDocument.read(null,"a".repeat(30001))}
        assertFailsWith<ZZException>{OfferRules.template("{{notAllowed}}")}
    }
    private fun sample():Map<String,Any?> {
        val cell={s:String->mapOf<String,Any?>("type" to "tableCell","content" to listOf(p(s)))}
        val rows=(1..38).map{n->mapOf<String,Any?>("type" to "tableRow","content" to listOf(cell("条款 $n"),cell("中文待遇与工作安排说明：请仔细阅读并确认本录用通知书。")))}
        return OfferDocument.read(doc(mapOf("type" to "heading","attrs" to mapOf("level" to 1,"textAlign" to "center"),"content" to listOf(text("录用通知书"))),p("尊敬的张三："),p("录用岗位：软件工程师；工作地点：上海；月薪：15000元。"),mapOf("type" to "table","content" to rows),mapOf("type" to "pageBreak"),p("请在北京时间2026年12月31日前回复。")))
    }
    @Test fun createsEditableWordWithRealTablesAndPageBreaks(){
        XWPFDocument(OfferDocumentWriter.docx(sample(),false,"录用通知书").inputStream()).use{word->
            assertEquals(1,word.tables.size);assertEquals(38,word.tables[0].numberOfRows)
            assertTrue(word.paragraphs.any{it.text=="录用通知书"});assertTrue(word.document.xmlText().contains("type=\"page\""))
            assertTrue(word.tables[0].getRow(0).getCell(0).text.contains("条款 1"))
            assertFalse(word.paragraphs.any{it.text.contains("内部备注")})
        }
    }
    @Test fun tablesPreserveMergesNestedContentLinksAndPictures(){
        fun cell(value:String,colspan:Int=1,rowspan:Int=1,extra:List<Map<String,Any?>> = emptyList()):Map<String,Any?> = mapOf("type" to "tableCell","attrs" to mapOf("colspan" to colspan,"rowspan" to rowspan),"content" to (listOf(p(value))+extra))
        fun row(vararg cells:Map<String,Any?>):Map<String,Any?> = mapOf("type" to "tableRow","content" to cells.toList())
        val nested=mapOf<String,Any?>("type" to "table","content" to listOf(row(cell("内层"))))
        val table=mapOf<String,Any?>("type" to "table","content" to listOf(row(cell("合并",2,2),cell("右上")),row(cell("右下",extra=listOf(nested)))))
        val pixel=java.awt.image.BufferedImage(2,2,java.awt.image.BufferedImage.TYPE_INT_RGB)
        val output=java.io.ByteArrayOutputStream();ImageIO.write(pixel,"png",output)
        val src="data:image/png;base64,"+java.util.Base64.getEncoder().encodeToString(output.toByteArray())
        val linked=text("访问网站")+mapOf("marks" to listOf(mapOf("type" to "link","attrs" to mapOf("href" to "https://example.com"))))
        val source=OfferDocument.read(doc(table,mapOf("type" to "paragraph","content" to listOf(linked)),mapOf("type" to "image","attrs" to mapOf("src" to src,"width" to 100))))
        XWPFDocument(OfferDocumentWriter.docx(source,false,"表格图片验证").inputStream()).use{word->
            assertEquals(2,word.tables[0].getRow(0).tableCells.size)
            assertEquals(java.math.BigInteger.valueOf(2),word.tables[0].getRow(0).getCell(0).ctTc.tcPr.gridSpan.`val`)
            assertTrue(word.document.xmlText().contains("vMerge"))
            assertEquals(1,word.tables[0].getRow(1).getCell(1).tables.size)
            assertEquals(1,word.allPictures.size);assertTrue(word.hyperlinks.any{it.url=="https://example.com"})
        }
    }
    @Test fun convertsChineseWordToReadablePdf(){
        val executable=System.getProperty("hr.document.soffice");assumeTrue(!executable.isNullOrBlank(),"Supply hr.document.soffice for real conversion QA")
        val folder=Path.of(".local/offer-document-test").toAbsolutePath();Files.createDirectories(folder)
        val work=Files.createTempDirectory(folder,"render-");val source=work.resolve("Offer.docx")
        Files.write(source,OfferDocumentWriter.docx(sample(),false,"录用通知书"));OfferDocumentWriter.pdf(source,work,executable)
        Loader.loadPDF(work.resolve("Offer.pdf").toFile()).use{pdf->
            val text=PDFTextStripper().getText(pdf);assertTrue(text.contains("录用通知书"),"Chinese title must survive");assertTrue(text.contains("15000"));assertTrue(pdf.numberOfPages>=2)
            val renderer=PDFRenderer(pdf);for(i in 0 until pdf.numberOfPages)ImageIO.write(renderer.renderImageWithDPI(i,110f),"png",work.resolve("page-${i+1}.png").toFile())
        }
        println("OFFER_DOCUMENT_QA=$work")
    }
}
