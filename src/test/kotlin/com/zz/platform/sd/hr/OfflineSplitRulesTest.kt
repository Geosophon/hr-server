package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.OfflineSplitRules
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.pdmodel.common.PDRectangle
import java.io.ByteArrayOutputStream
import kotlin.test.*

class OfflineSplitRulesTest {
    @Test fun `groups preserve explicit order and reject omissions duplicates foreign pages and empty groups`() {
        val keys=listOf("9007199254740993","b","c")
        assertEquals(listOf(listOf("c","9007199254740993"),listOf("b")),OfflineSplitRules.groups(listOf(listOf("c","9007199254740993"),listOf("b")),keys))
        for(groups in listOf(listOf(keys),listOf(emptyList(),keys),listOf(listOf("b"),listOf("c")),listOf(listOf("b","b"),listOf("c")),listOf(listOf("foreign","b"),listOf("c"))))assertFailsWith<ZZException>{OfflineSplitRules.groups(groups,keys)}
    }
    @Test fun `PDF groups preserve pages and their selected order without modifying the source`() {
        val original=PDDocument().use{doc->(1..3).forEach{number->val page=PDPage(PDRectangle(number*100f,200f));doc.addPage(page);PDPageContentStream(doc,page).use{stream->stream.beginText();stream.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA),12f);stream.newLineAtOffset(10f,100f);stream.showText("Person $number");stream.endText()}};ByteArrayOutputStream().use{doc.save(it);it.toByteArray()}}
        assertEquals(3,OfflineSplitRules.pdfPageCount(original))
        val split=OfflineSplitRules.pdfGroups(original,listOf(listOf("3","1"),listOf("2")))
        assertContentEquals(split[0],OfflineSplitRules.pdfGroups(original,listOf(listOf("3","1"),listOf("2")))[0])
        Loader.loadPDF(split[0]).use{assertEquals(2,it.numberOfPages);assertEquals(300f,it.getPage(0).mediaBox.width);assertEquals(100f,it.getPage(1).mediaBox.width);assertTrue(PDFTextStripper().getText(it).indexOf("Person 3")<PDFTextStripper().getText(it).indexOf("Person 1"))}
        Loader.loadPDF(split[1]).use{assertEquals(1,it.numberOfPages);assertEquals(200f,it.getPage(0).mediaBox.width)}
        assertEquals(3,OfflineSplitRules.pdfPageCount(original))
        assertFailsWith<ZZException>{OfflineSplitRules.pdfGroups(original,listOf(listOf("1"),listOf("4","3")))}
        assertFailsWith<ZZException>{OfflineSplitRules.pdfPageCount("broken".toByteArray())}
    }
}
