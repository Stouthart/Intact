package nl.stouthart.intact

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Outline
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.LinearLayout

/** Shown, or gone and taking no room. */
var View.shown: Boolean
    get() = visibility == View.VISIBLE
    set(v) {
        visibility = if (v) View.VISIBLE else View.GONE
    }

/** Rounds the view's corners by [dp], as the app's icon in a head has them. */
fun View.rounded(dp: Int) {
    clipToOutline = true
    outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, dp * view.resources.displayMetrics.density)
    }
}

/**
 * What it holds, one under the other, in the middle and no wider than its android:maxWidth, its own padding counted
 * in: a card doesn't stretch across a tablet's screen. A LinearLayout itself, not a frame around one: a level less
 * for the cards' views, within lint's limit.
 */
class Capped(context: Context, attrs: AttributeSet?) : LinearLayout(context, attrs) {
    private val widest: Int
    private val start = paddingLeft
    private val end = paddingRight
    private var added = 0

    init {
        orientation = VERTICAL
        val a = context.obtainStyledAttributes(attrs, intArrayOf(android.R.attr.maxWidth))
        widest = a.getDimensionPixelSize(0, Int.MAX_VALUE)
        a.recycle()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val extra = maxOf(0, (MeasureSpec.getSize(widthSpec) - widest) / 2)
        if (extra != added) {
            added = extra
            setPadding(start + extra, paddingTop, end + extra, paddingBottom)
        }
        super.onMeasure(widthSpec, heightSpec)
    }
}

/**
 * What lies behind frosted glass (Glass): the cards that scroll on under a page's head. It draws what it holds
 * through a drawing of its own, which the glass over it draws once more, blurred; what changes in it, as cards that
 * scroll, shows in both without either being drawn anew.
 */
class Behind(context: Context, attrs: AttributeSet?) : FrameLayout(context, attrs) {
    val drawing = RenderNode("behind")

    override fun dispatchDraw(canvas: Canvas) {
        if (!canvas.isHardwareAccelerated) return super.dispatchDraw(canvas)
        drawing.setPosition(0, 0, width, height)
        val into = drawing.beginRecording()
        try {
            super.dispatchDraw(into)
        } finally {
            drawing.endRecording()
        }
        canvas.drawRenderNode(drawing)
    }
}

private const val BLUR_DP = 34f // A blur of 20dp, as a web page counts one (its spread; this is the radius)
private const val SATURATE = 1.8f

/**
 * Frosted glass, as a page's head is: what is [behind] it shows through blurred, its colors
 * stronger, under a wash of the page's ground; what it holds is drawn over that. Without something behind it, the
 * page's ground alone.
 */
class Glass(context: Context, attrs: AttributeSet?) : LinearLayout(context, attrs) {
    private val blurred = RenderNode("glass").apply {
        val radius = BLUR_DP * resources.displayMetrics.density
        val colors = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(SATURATE) })
        setRenderEffect(RenderEffect.createColorFilterEffect(colors, RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)))
    }
    private val here = IntArray(2)
    private val there = IntArray(2)

    /** What scrolls under this glass. */
    var behind: Behind? = null
        set(b) {
            field = b
            invalidate()
        }

    init {
        setWillNotDraw(false) // The glass itself, under what it holds
    }

    // A touch on the glass that none of its buttons takes is the glass's: not one for the choice that scrolled
    // under it, which the page beneath would get otherwise.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent) = true

    override fun onDraw(canvas: Canvas) {
        val b = behind
        if (b == null || !canvas.isHardwareAccelerated) return canvas.drawColor(context.getColor(R.color.bg))
        getLocationInWindow(here)
        b.getLocationInWindow(there)
        blurred.setPosition(0, 0, width, height)
        val into = blurred.beginRecording()
        try {
            into.translate((there[0] - here[0]).toFloat(), (there[1] - here[1]).toFloat())
            into.drawRenderNode(b.drawing)
        } finally {
            blurred.endRecording()
        }
        canvas.drawColor(context.getColor(R.color.bg)) // Under the blur: where nothing lies behind, the page's ground
        canvas.drawRenderNode(blurred)
        canvas.drawColor(context.getColor(R.color.glass))
    }
}
