package dev.t3talk

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.view.View

/** A fictional street grid for screenshots. No maps SDK, device location or third-party map tiles. */
internal class DemoRoute(context: Context) : View(context) {
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    override fun onDraw(canvas: Canvas) = with(canvas) {
        save()
        scale(this@DemoRoute.width / 412f, this@DemoRoute.height / 892f)
        fun block(x: Float, y: Float, w: Float, h: Float, radius: Float, tint: Int) {
            pen.style = Paint.Style.FILL
            pen.color = tint
            drawRoundRect(x, y, x + w, y + h, radius, radius, pen)
        }
        fun caption(text: String, x: Float, y: Float, size: Float, tint: Int, bold: Boolean = false) {
            pen.style = Paint.Style.FILL
            pen.color = tint
            pen.textSize = size
            pen.typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
            drawText(text, x, y, pen)
        }
        fun route(shape: Path, tint: Int, stroke: Float) {
            pen.style = Paint.Style.STROKE
            pen.strokeWidth = stroke
            pen.color = tint
            drawPath(shape, pen)
        }

        drawColor(0xff242e42.toInt())
        save()
        rotate(-19f, 206f, 440f)
        for (i in -4..10) for (j in -4..18) {
            val x = i * 70f - 19f
            val y = j * 64f + 4f
            val park = (i in 4..6 && j in 3..4) || (i in -1..1 && j in 8..10)
            block(x, y, 65f, 59f, 5f, if (park) 0xff244542.toInt() else 0xff151f30.toInt())
            if (!park) {
                val building = 0xff1d283b.toInt()
                block(x + 6, y + 6, 32f, 19f, 3f, building)
                block(x + 42, y + 6, 15f, 32f, 3f, building)
                block(x + 6, y + 29, 21f, 24f, 3f, building)
                block(x + 31, y + 42, 27f, 11f, 3f, building)
            }
        }
        val river = Path().apply {
            moveTo(-200f, 166f)
            cubicTo(121f, 141f, 143f, 21f, 357f, 224f)
            cubicTo(520f, 371f, 302f, 546f, 599f, 724f)
        }
        route(river, 0xff153052.toInt(), 49f)
        route(river, 0xff19517d.toInt(), 38f)
        val roads = Path().apply {
            for (i in -1..4) {
                moveTo(-150f, 130f + i * 192f)
                lineTo(605f, 130f + i * 192f)
            }
            for (i in -1..4) {
                moveTo(49f + 140 * i, -100f)
                lineTo(49f + 140 * i, 1080f)
            }
        }
        route(roads, 0xff344258.toInt(), 9f)
        caption(context.ui("Am Park", "Park Lane"), 69f, 316f, 12f, 0xff9faabe.toInt())
        caption(context.ui("Westviertel", "West End"), 76f, 443f, 16f, 0xff9faabe.toInt(), true)
        caption(context.ui("Stadtgarten", "City Park"), 257f, 231f, 12f, 0xff89baa7.toInt())
        caption(context.ui("Seestraße", "Lake Street"), 235f, 507f, 12f, 0xff9faabe.toInt())
        val path = Path().apply {
            moveTo(189f, 533f)
            lineTo(189f, 337f)
            quadTo(189f, 322f, 174f, 322f)
            lineTo(63f, 322f)
            quadTo(49f, 322f, 49f, 307f)
            lineTo(49f, 145f)
            quadTo(49f, 130f, 36f, 130f)
            lineTo(-85f, 130f)
        }
        route(path, 0xff123673.toInt(), 17f)
        route(path, 0xff6ba5ff.toInt(), 10f)
        restore()
        pen.style = Paint.Style.FILL
        pen.color = 0x484493ff
        drawCircle(220f, 534f, 53f, pen)
        rotate(-19f, 220f, 534f)
        val pointer = Path().apply {
            moveTo(220f, 508f)
            lineTo(239f, 551f)
            lineTo(220f, 543f)
            lineTo(201f, 551f)
            close()
        }
        route(pointer, 0xffd9ecff.toInt(), 6f)
        pen.style = Paint.Style.FILL
        pen.color = 0xff3687ff.toInt()
        drawPath(pointer, pen)
        rotate(19f, 220f, 534f)
        block(18f, 43f, 376f, 108f, 24f, 0xff114c49.toInt())
        val white = 0xfff0fffc.toInt()
        route(Path().apply {
            moveTo(85f, 121f)
            lineTo(85f, 96f)
            quadTo(85f, 84f, 73f, 84f)
            lineTo(48f, 84f)
            moveTo(62f, 70f)
            lineTo(48f, 84f)
            lineTo(62f, 98f)
        }, white, 6f)
        caption("350 m", 114f, 94f, 32f, white, true)
        caption(context.ui("Links in die Straße Am Park", "Turn left onto Park Lane"), 114f, 122f, 17f, 0xffc7e9e3.toInt())
        block(-1f, 819f, 414f, 100f, 24f, 0xff101823.toInt())
        caption("12 min", 26f, 860f, 24f, 0xff8cdfc1.toInt(), true)
        caption(context.ui("5,8 km   ·   17:20", "5.8 km   ·   17:20"), 120f, 859f, 17f, 0xffe6ebf7.toInt())
        caption("DEMO", 339f, 858f, 12f, 0xff91a2bc.toInt(), true)
        restore()
    }
}
