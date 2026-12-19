package nl.stouthart.intact

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

private const val WIDEST_DP = 120 // A choice: three times as wide as it's tall, at most

/** How long anything that moves takes: the pill here, a folding card and its arrow. */
const val MOVE_MS = 100L

/**
 * A row of choices: one track, as long as its choices, with one pill on it at the chosen one, which slides to a new
 * choice. A choice is 120dp wide, or its share of the row where that is less: a third for two or three. The
 * choices are its children, each a TextView of the same weight.
 */
class Choices(context: Context, attrs: AttributeSet?) : LinearLayout(context, attrs) {
    private val track = context.getDrawable(R.drawable.segment)!!
    private val pill = context.getDrawable(R.drawable.segment_on)!!
    private var at = 0f // The pill's place, in choices from the row's start
    private var slide: ValueAnimator? = null

    /** The chosen one's place, from 0; -1 for none yet. */
    var chosen = -1
        private set

    init {
        orientation = HORIZONTAL
        setWillNotDraw(false) // The track and the pill, under the choices' names
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val widest = (WIDEST_DP * resources.displayMetrics.density).toInt()
        val each = minOf(widest, MeasureSpec.getSize(widthSpec) / maxOf(3, childCount))
        super.onMeasure(MeasureSpec.makeMeasureSpec(each * childCount, MeasureSpec.EXACTLY), heightSpec)
    }

    override fun onDraw(canvas: Canvas) {
        track.setBounds(0, 0, width, height)
        track.draw(canvas)
        if (chosen < 0 || childCount == 0) return
        val each = width / childCount
        val from = (at * each).roundToInt()
        val x = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - each - from else from
        pill.setBounds(x, 0, x + each, height)
        pill.draw(canvas)
    }

    /**
     * Marks choice [to]. With [slide], the pill slides there from where it stood, and [then] runs once it is there:
     * not for a slide a newer choice overtook. Without, or as the first choice, it stands there at once.
     */
    fun choose(to: Int, slide: Boolean = false, then: (() -> Unit)? = null) {
        for (i in 0 until childCount) {
            val v = getChildAt(i) as TextView
            v.isSelected = i == to // TalkBack says "Selected" on the chosen one.
            v.setTextColor(context.getColor(if (i == to) R.color.accent_text else R.color.text))
        }
        val moves = slide && chosen >= 0 && chosen != to && isLaidOut
        chosen = to
        this.slide?.cancel()
        if (!moves) {
            at = to.toFloat()
            invalidate()
            then?.invoke()
            return
        }
        this.slide = ValueAnimator.ofFloat(at, to.toFloat()).apply {
            duration = MOVE_MS
            addUpdateListener {
                at = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var overtaken = false

                override fun onAnimationCancel(a: Animator) {
                    overtaken = true
                }

                override fun onAnimationEnd(a: Animator) {
                    if (!overtaken) then?.invoke()
                }
            })
            start()
        }
    }
}
