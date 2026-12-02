package dev.talkie.watch

import android.content.Context
import android.util.AttributeSet
import android.widget.LinearLayout

/**
 * Reports that it can scroll sideways, which tells Wear OS's swipe-to-dismiss to leave
 * horizontal swipes on this screen to the app (the Morse screen uses one to go back).
 */
class SwipeGuardLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {
    override fun canScrollHorizontally(direction: Int): Boolean = isShown
}
