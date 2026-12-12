
package android.graphics

/** Minimal stand-in for the platform class, enough for the label arithmetic. */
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
    override fun toString(): String = "RectF($left, $top, $right, $bottom)"
}
