package nl.stouthart.intact

import android.content.Context
import android.util.AttributeSet
import android.view.ViewGroup

/**
 * The width of the app's name and its ›, [above] wide, before the page's own name, [name] wide: whole where both fit
 * in [room], else none, the page's name alone.
 */
internal fun wholeAbove(room: Int, above: Int, name: Int) = if (above + name <= room) above else 0

/**
 * A head's trail, as SoPlay's: the app's name in green, its ›, and the page's own name, its three children in that
 * order, on one baseline. The first two show where the page has them; whole where they fit before the page's name, else
 * not at all ([wholeAbove]). The page's name ends in … where it doesn't fit alone either.
 */
class Trail(context: Context, attrs: AttributeSet?) : ViewGroup(context, attrs) {
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val above = getChildAt(0)
        val sep = getChildAt(1)
        val name = getChildAt(2)
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        fun exactly(width: Int) = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY)
        val room = if (MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE
        else MeasureSpec.getSize(widthSpec)
        name.measure(free, free)
        var lead = 0 // The app's name and its ›, where they show
        if (above.visibility != GONE) {
            above.measure(free, free)
            sep.measure(free, free)
            lead = wholeAbove(room, above.measuredWidth + sep.measuredWidth, name.measuredWidth)
            above.measure(exactly(if (lead > 0) above.measuredWidth else 0), free)
            sep.measure(exactly(if (lead > 0) sep.measuredWidth else 0), free)
        }
        val nameWidth = minOf(name.measuredWidth, room - lead)
        name.measure(exactly(nameWidth), free)
        setMeasuredDimension(resolveSize(lead + nameWidth, widthSpec), resolveSize(name.measuredHeight, heightSpec))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val base = getChildAt(2).baseline
        var x = 0
        for (i in 0 until childCount) {
            val v = getChildAt(i)
            if (v.visibility == GONE) continue
            val from = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - x - v.measuredWidth else x
            val y = base - v.baseline
            v.layout(from, y, from + v.measuredWidth, y + v.measuredHeight)
            x += v.measuredWidth
        }
    }
}
