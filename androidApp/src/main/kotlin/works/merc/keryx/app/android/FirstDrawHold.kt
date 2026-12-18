package works.merc.keryx.app.android

import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver

/**
 * Holds back [content]'s first draw, which keeps the system's own launch screen up, until [release]
 * or for at most [timeoutMillis] — so an ordinary start, whose database opens in a moment, goes
 * straight from the launch screen to the app instead of flashing a waiting screen in between.
 *
 * Holds only the drawing, never the main thread: each refused frame schedules the next one.
 */
internal class FirstDrawHold(private val content: View, timeoutMillis: Long) : ViewTreeObserver.OnPreDrawListener {
    private val deadline = SystemClock.uptimeMillis() + timeoutMillis
    private var released = false

    init {
        content.viewTreeObserver.addOnPreDrawListener(this)
    }

    /** Lets the next frame draw. Main thread only; later calls do nothing. */
    fun release() {
        released = true
    }

    override fun onPreDraw(): Boolean {
        if (!released && SystemClock.uptimeMillis() < deadline) return false
        content.viewTreeObserver.removeOnPreDrawListener(this)
        return true
    }
}
