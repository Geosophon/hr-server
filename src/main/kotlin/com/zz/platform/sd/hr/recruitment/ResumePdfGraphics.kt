package com.zz.platform.sd.hr.recruitment

import org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.graphics.image.PDImage
import java.awt.geom.Point2D
import kotlin.math.abs

/** Detect visible raster/outlined content absent from the extracted text layer. */
internal class ResumePdfGraphics(page:PDPage):PDFGraphicsStreamEngine(page) {
    private var imageArea=0.0
    private var paintedPaths=0
    private var point:Point2D=Point2D.Float()
    private var start:Point2D=point
    fun coversBody():Boolean {
        processPage(page)
        val box=page.cropBox
        val area=box.width.toDouble()*box.height.toDouble()
        return area.isFinite()&&area>0&&imageArea>=area*0.5
    }
    fun hasUnextractedGraphics(textCharacters:Int)=paintedPaths>maxOf(100,textCharacters*2)
    override fun drawImage(image:PDImage) {
        val matrix=graphicsState.currentTransformationMatrix
        val area=abs(matrix.scaleX.toDouble()*matrix.scaleY-matrix.shearX.toDouble()*matrix.shearY)
        if(area.isFinite())imageArea+=area
    }
    override fun appendRectangle(p0:Point2D,p1:Point2D,p2:Point2D,p3:Point2D){point=p0;start=p0}
    override fun moveTo(x:Float,y:Float){point=Point2D.Float(x,y);start=point}
    override fun lineTo(x:Float,y:Float){point=Point2D.Float(x,y)}
    override fun curveTo(x1:Float,y1:Float,x2:Float,y2:Float,x3:Float,y3:Float){point=Point2D.Float(x3,y3)}
    override fun getCurrentPoint():Point2D=point
    override fun closePath(){point=start}
    override fun clip(windingRule:Int){}
    override fun endPath(){}
    override fun strokePath(){paintedPaths++}
    override fun fillPath(windingRule:Int){paintedPaths++}
    override fun fillAndStrokePath(windingRule:Int){paintedPaths++}
    override fun shadingFill(shadingName:COSName){paintedPaths++}
}
