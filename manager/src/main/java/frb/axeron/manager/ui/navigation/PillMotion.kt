package frb.axeron.manager.ui.navigation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max

internal enum class TabAction { Reselect, ReturnToTab, SwitchTab }

/**
 * One continuously retargetable spring for the capsule. Each component is
 * the expansion of a tab. A long jump never opens labels along the way.
 * Retargeting keeps the current widths AND velocities, including on reversal.
 */
internal class PillMotion(private val count: Int) {
    private val widths = Array(count) { mutableFloatStateOf(if (it == 0) 1f else 0f) }
    private val velocities = FloatArray(count)
    private val presses = Array(count) { mutableFloatStateOf(0f) }
    var target = 0
        private set
    var running by mutableStateOf(false)
        private set

    fun weight(index: Int) = widths[index].floatValue
    fun press(index: Int) = presses[index].floatValue

    // Called on the input thread for EVERY click. Only drawing waits for vsync.
    fun tap(index: Int, route: String, current: String?, parent: String?): TabAction {
        presses[index].floatValue = 1f
        running = true
        aimAt(index)
        return when (route) {
            current -> TabAction.Reselect
            parent -> TabAction.ReturnToTab
            else -> TabAction.SwitchTab
        }
    }

    fun aimAt(index: Int) {
        if (target == index) return
        target = index
        running = true
    }

    /** Rebase on the displayed position at the end of a drag or a change in tab count. */
    fun place(position: Float, destination: Int) {
        val p = position.coerceIn(0f, count - 1f)
        for (i in 0 until count) {
            widths[i].floatValue = max(0f, 1f - abs(i - p))
            velocities[i] = 0f
            presses[i].floatValue = 0f
        }
        target = destination
        running = p != destination.toFloat()
    }

    fun advance(seconds: Float, durationScale: Float) {
        if (!running) return
        if (durationScale <= 0f) {
            place(target.toFloat(), target)
            return
        }
        // Exact solution of a critically damped spring over the real frame
        // interval. A missed frame needs one update, never a catch-up loop.
        val dt = (seconds / durationScale).coerceIn(0f, 1f)
        val omega = 35f
        val decay = exp(-omega * dt)
        var moving = false
        for (i in 0 until count) {
            val destination = if (i == target) 1f else 0f
            val delta = weight(i) - destination
            val v = velocities[i]
            val step = (v + omega * delta) * dt
            val error = (delta + step) * decay
            velocities[i] = (v - omega * step) * decay
            widths[i].floatValue = (destination + error).coerceIn(0f, 1f)
            val remaining = max(0f, press(i) - dt / 0.105f)
            presses[i].floatValue = remaining
            if (abs(error) > 0.001f || abs(velocities[i]) > 0.035f || remaining > 0f) moving = true
        }
        if (!moving) place(target.toFloat(), target)
    }
}

/** This clock only selects animation specs. It never gates a navigation call. */
internal class TransitionTiming {
    private var lastNavigation = -1L
    private var quickUntil = -1L
    fun started(now: Long) {
        quickUntil = if (lastNavigation >= 0L && now - lastNavigation in 0L..210L) now + 115L else -1L
        lastNavigation = now
    }

    fun quick(now: Long) = now <= quickUntil
}
