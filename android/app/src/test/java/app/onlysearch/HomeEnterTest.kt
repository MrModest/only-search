package app.onlysearch

import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.BroadcastFrameClock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeEnterTest {
    @Test fun resumeAfterInterruptedReturnRestoresHomeOpacity() = runBlocking {
        val clock = BroadcastFrameClock()
        val enter = Animatable(1f)
        var frame = 0L
        fun nextFrame() { clock.sendFrame(frame); frame += 16_000_000L }

        val returning = launch(clock, start = CoroutineStart.UNDISPATCHED) { enter.resumeHome(true) }
        repeat(5) { nextFrame(); yield() }
        assertTrue("return fade should be partway through", enter.value > 0f && enter.value < 1f)
        returning.cancelAndJoin()

        // The first resume already consumed returningFromApp when the next resume cancels it.
        val resumed = launch(clock, start = CoroutineStart.UNDISPATCHED) { enter.resumeHome(false) }
        repeat(120) { nextFrame(); yield() }
        assertTrue("resume animation finished", resumed.isCompleted)
        assertEquals("home must become fully opaque", 1f, enter.value, 0f)
    }
}
