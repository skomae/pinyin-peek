
package android.graphics

/**
 * Minimal stand-in for the platform class, enough for the label arithmetic and the zone
 * geometry. Only the members the shipping code calls are here, and every one of them
 * mutates exactly as android.graphics.RectF does — a difference here would let a check
 * pass off-device that would behave differently on a phone.
 */
class RectF(@JvmField var left: Float, @JvmField var top: Float, @JvmField var right: Float, @JvmField var bottom: Float) {
    constructor() : this(0f, 0f, 0f, 0f)
    constructor(other: RectF) : this(other.left, other.top, other.right, other.bottom)
    fun width(): Float = right - left
    fun height(): Float = bottom - top
    fun centerX(): Float = (left + right) * 0.5f
    fun centerY(): Float = (top + bottom) * 0.5f
    fun union(o: RectF) {
        left = minOf(left, o.left); top = minOf(top, o.top)
        right = maxOf(right, o.right); bottom = maxOf(bottom, o.bottom)
    }

    fun offset(dx: Float, dy: Float) { left += dx; top += dy; right += dx; bottom += dy }

    /** Grows (or, with a negative delta, shrinks) by [dx] on the left and right, [dy] top and bottom. */
    fun inset(dx: Float, dy: Float) {
        left += dx; top += dy; right -= dx; bottom -= dy
    }

    /** Shrinks to the intersection; false and an empty rect when they do not overlap. */
    fun intersect(o: RectF): Boolean {
        if (left < o.right && o.left < right && top < o.bottom && o.top < bottom) {
            left = maxOf(left, o.left); top = maxOf(top, o.top)
            right = minOf(right, o.right); bottom = minOf(bottom, o.bottom)
            return true
        }
        setEmpty()
        return false
    }

    fun contains(o: RectF): Boolean =
        left <= o.left && o.right <= right && top <= o.top && o.bottom <= bottom

    fun contains(x: Float, y: Float): Boolean = x >= left && x < right && y >= top && y < bottom

    fun setEmpty() { left = 0f; top = 0f; right = 0f; bottom = 0f }

    override fun toString(): String = "RectF($left, $top, $right, $bottom)"

    companion object {
        fun intersects(a: RectF, b: RectF): Boolean =
            a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom
    }
}
