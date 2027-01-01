import kotlinx.coroutines.delay
import org.openrndr.Dispatcher
import org.openrndr.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

class TestDispatcher {
    @OptIn(ExperimentalTime::class)
    private fun waitMillis(millis: Long) {
        val end = Clock.System.now().toEpochMilliseconds() + millis
        @Suppress("ControlFlowWithEmptyBody")
        while (Clock.System.now().toEpochMilliseconds() <= end) {
        }
    }

    @Test
    fun runsWhatIsLaunchedWhenItExecutes() {
        val dispatcher = Dispatcher()
        var ran = false
        dispatcher.launch { ran = true }
        assertFalse(ran)
        dispatcher.execute()
        assertTrue(ran)
    }

    @Test
    fun endsACoroutineThatWaitsWhenItStops() {
        val dispatcher = Dispatcher()
        var resumed = false
        var ended = false
        val job = dispatcher.launch {
            try {
                delay(100_000)
                resumed = true
            } finally {
                ended = true
            }
        }
        dispatcher.execute()
        assertFalse(ended)
        dispatcher.stop()
        assertTrue(ended, "the finally block ran")
        assertFalse(resumed)
        assertTrue(job.isCancelled)
        assertTrue(job.isCompleted)
    }

    @Test
    fun endsACoroutineThatIsQueuedWhenItStops() {
        val dispatcher = Dispatcher()
        var ran = false
        val job = dispatcher.launch { ran = true }
        dispatcher.stop()
        assertFalse(ran)
        assertTrue(job.isCancelled)
        assertTrue(job.isCompleted, "who waits for the job goes on")
    }

    @Test
    fun endsACoroutineThatIsLaunchedAfterItStopped() {
        val dispatcher = Dispatcher()
        dispatcher.stop()
        var ran = false
        val job = dispatcher.launch { ran = true }
        assertFalse(ran)
        assertTrue(job.isCancelled)
        assertTrue(job.isCompleted)
    }

    @Test
    fun endsTheQueuedCoroutinesAfterTheOneThatStopsIt() {
        val dispatcher = Dispatcher()
        val ran = mutableListOf<String>()
        dispatcher.launch {
            ran.add("first")
            dispatcher.stop()
        }
        val second = dispatcher.launch { ran.add("second") }
        dispatcher.execute()
        assertEquals(listOf("first"), ran)
        assertTrue(second.isCancelled)
        assertTrue(second.isCompleted)
    }

    @Test
    fun endsTheDelayedCoroutinesThatAreDueAfterTheOneThatStopsIt() {
        val dispatcher = Dispatcher()
        var resumed = false
        var ended = false
        dispatcher.launch {
            delay(1)
            dispatcher.stop()
        }
        val second = dispatcher.launch {
            try {
                delay(1)
                resumed = true
            } finally {
                ended = true
            }
        }
        dispatcher.execute()
        waitMillis(5)
        dispatcher.execute()
        assertTrue(dispatcher.stopped)
        assertTrue(ended, "the finally block ran")
        assertFalse(resumed, "the coroutine did not go on after the dispatcher stopped")
        assertTrue(second.isCancelled)
        assertTrue(second.isCompleted)
    }
}
