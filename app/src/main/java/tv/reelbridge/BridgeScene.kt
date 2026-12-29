package tv.reelbridge

import android.content.Context
import android.graphics.*
import android.view.View
import kotlin.math.sin
import kotlin.random.Random

/** Decorative vector landscape, sized in a 1280 × 720 design space. */
internal class BridgeScene(context: Context) : View(context) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private val horizon = LinearGradient(0f, 0f, 0f, 720f,
        intArrayOf(0xff0a1525.toInt(),0xff15334a.toInt(),0xff24586a.toInt(),0xff0a2637.toInt(),0xff081420.toInt()),
        floatArrayOf(0f,.42f,.64f,.79f,1f),Shader.TileMode.CLAMP)
    private val fade = LinearGradient(250f,0f,990f,0f,0x000A1322,0xff091320.toInt(),Shader.TileMode.CLAMP)
    private val halo = RadialGradient(426f,349f,200f,0x6058e6ce,0x0058e6ce,Shader.TileMode.CLAMP)
    private val moon = LinearGradient(426f,286f,426f,420f,0xffb5ffe5.toInt(),0xff48c5bd.toInt(),Shader.TileMode.CLAMP)

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        c.scale(width/1280f, height/720f)
        val p = ink
        val rand = Random(135)
        fun line(x: Float,y: Float,a: Float,b: Float,w: Float,col: Int) {
            p.color=col
            p.strokeWidth=w
            c.drawLine(x,y,a,b,p)
        }
        p.shader=horizon
        c.drawPaint(p)
        p.shader=halo
        c.drawPaint(p)
        p.shader=null
        repeat(116) {
            p.color = Color.argb(rand.nextInt(35,190),216,252,255)
            c.drawCircle(rand.nextFloat()*800,rand.nextFloat()*365,rand.nextFloat()*1.25f+.32f,p)
        }
        p.shader=moon
        c.drawCircle(426f,349f,65f,p)
        p.shader=null
        fun ridge(col:Int, vararg pts:Int) {
            val path=Path().apply {
                moveTo(0f,488f)
                for (i in pts.indices step 2) lineTo(pts[i].toFloat(), pts[i+1].toFloat())
                lineTo(810f,488f)
                close()
            }
            p.color=col
            c.drawPath(path,p)
        }
        ridge(0xff286173.toInt(),0,337,76,373,138,358,246,388,305,365,355,383,424,359,465,376,585,324,650,355,760,316)
        ridge(0xff1b445b.toInt(),0,322,112,373,166,352,271,408,351,388,451,427,522,382,636,353,794,385)
        ridge(0xff113249.toInt(),0,398,82,366,167,392,251,426,311,418,404,446,502,430,621,397,704,418,806,379)
        repeat(250) {
            val y=rand.nextFloat()
            val x=rand.nextFloat()*790
            val tint=if (kotlin.math.abs(x-426)<58f-y*31f) 0x467ee4cc else 0x1842b8bc
            line(x,489f+y*210,x+rand.nextFloat()*60+3,489f+y*210,1+y*1.8f,tint)
        }
        val steel=0xff091e31.toInt()
        for (tower in listOf(146f,535f)) {
            line(tower,299f,tower,509f,10f,steel)
            line(tower-3,302f,tower-3,432f,1f,0xff488494.toInt())
            line(tower-12,501f,tower+12,501f,14f,steel)
            p.color=0xffffb381.toInt()
            c.drawCircle(tower,299f,2.2f,p)
        }
        for (x in -20..790 step 3) {
            val a = x.toFloat()
            val t = (a-146)/389
            val y = if (t in 0f..1f) 312+360*t*(1-t) else
                312+103*sin((if(t<0) -t else t-1)*2.62f)
            if ((x+20)%12==0) line(a,y,a,438f,1.55f,0xff112d3e.toInt())
            p.color=steel
            c.drawCircle(a,y,2.45f,p)
        }
        line(0f,441f,812f,441f,13f,steel)
        for(x in 0..800 step 12) {
            p.color=0xffeae4bc.toInt()
            c.drawCircle(x.toFloat(),434f,1.47f,p)
        }
        p.color=0xff081926.toInt()
        val hill=Path().apply {
            moveTo(0f,445f);quadTo(116f,462f,183f,533f);lineTo(52f,547f)
            quadTo(134f,583f,243f,584f);quadTo(354f,594f,476f,699f)
            lineTo(716f,720f);lineTo(0f,720f);close()
        }
        c.drawPath(hill,p)
        repeat(42) {
            val x=rand.nextFloat()*158
            val y=474f+x*.38f
            val h=rand.nextFloat()*84+27
            val tree=Path().apply {
                moveTo(x,y-h);lineTo(x-h*.16f,y+4);lineTo(x+h*.16f,y+4);close()
            }
            c.drawPath(tree,p)
        }
        p.shader=fade
        c.drawPaint(p)
        p.shader=null
    }
}
