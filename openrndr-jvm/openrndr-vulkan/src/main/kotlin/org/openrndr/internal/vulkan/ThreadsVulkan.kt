package org.openrndr.internal.vulkan

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineDispatcher
import org.openrndr.Dispatcher
import org.openrndr.draw.DrawThread
import org.openrndr.draw.Drawer
import org.openrndr.internal.ResourceThread
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

private val logger = KotlinLogging.logger { }

/**
 * A draw thread of the Vulkan backend: a thread with a context of the driver of its own, see [DriverVulkan], and a
 * [drawer] of its own. Coroutines launched on [dispatcher] run on it, at the same time as the main thread.
 *
 * As with the draw threads of the OpenGL driver, what the thread made or changed is handed to another thread after
 * `Driver.instance.finish()` on the draw thread, and is used by one thread at a time. The thread has no window: it
 * draws to render targets it binds, and to a target of one pixel without.
 */
class DrawThreadVulkan internal constructor(private val driver: DriverVulkan) : DrawThread {
    private lateinit var realDrawer: Drawer
    private val realDispatcher = Dispatcher()

    /** counted down when the thread has its context and its drawer */
    private val ready = CountDownLatch(1)
    private val signal = Object()

    @Volatile
    private var stopped = false

    override val dispatcher: CoroutineDispatcher get() = realDispatcher

    /** the drawer of the thread, made on the thread */
    override val drawer: Drawer
        get() = ready.await().let { realDrawer }

    private val thread = thread(isDaemon = true, name = "DrawThreadVulkan") {
        driver.enterContext()
        try {
            realDrawer = Drawer(driver)
            // the thread waits for dispatched work or the next delay instead of polling
            realDispatcher.onWorkQueued = { synchronized(signal) { signal.notifyAll() } }
            ready.countDown()
            while (!stopped) {
                try {
                    realDispatcher.execute()
                } catch (e: Throwable) {
                    logger.error(e) { "Caught exception in draw thread." }
                }
                synchronized(signal) {
                    if (!stopped && !realDispatcher.shouldExecute) {
                        val due = realDispatcher.millisUntilNextDelay()
                        if (due == null || due > 0L) signal.wait(due?.coerceAtMost(1000L) ?: 1000L)
                    }
                }
            }
        } finally {
            ready.countDown()
            driver.drawThreads -= this
            driver.leaveContext()
        }
    }

    init {
        driver.drawThreads += this
    }

    /** ends the thread after the work it is at and waits for it, the work of its context is finished then */
    internal fun stop() {
        stopped = true
        synchronized(signal) { signal.notifyAll() }
        if (Thread.currentThread() !== thread) thread.join()
    }
}

/**
 * A resource thread of the Vulkan backend: [f] runs on a thread of its own, with a context of the driver of its own,
 * see [DriverVulkan]. As with the resource threads of the OpenGL driver, [f] calls `Driver.instance.finish()` before
 * it hands what it made to another thread. The work of the thread is finished when [f] returns.
 */
class ResourceThreadVulkan internal constructor(private val driver: DriverVulkan, f: () -> Unit) : ResourceThread {
    @Volatile
    private var stopped = false

    private val thread = thread(isDaemon = true, name = "ResourceThreadVulkan") {
        driver.enterContext()
        try {
            f()
        } catch (e: Throwable) {
            // interrupted by the driver that closes
            if (!stopped) logger.error(e) { "Caught exception in resource thread." }
        } finally {
            driver.resourceThreads -= this
            driver.leaveContext()
        }
    }

    init {
        driver.resourceThreads += this
        if (!thread.isAlive) driver.resourceThreads -= this
    }

    /**
     * Interrupts the thread and waits a while for it to end, for the driver that closes: a thread that waits or sleeps
     * ends, one that goes on is left
     * @return has the thread ended?
     */
    internal fun stop(): Boolean {
        stopped = true
        thread.interrupt()
        thread.join(1000)
        return !thread.isAlive
    }
}
