package org.openrndr.internal.vulkan

import kotlinx.coroutines.CoroutineDispatcher
import org.openrndr.draw.DrawThread
import org.openrndr.draw.Drawer
import org.openrndr.internal.ResourceThread
import kotlin.coroutines.CoroutineContext

/** runs what is dispatched to it on the main thread, between frames, see [DriverVulkan.runOnMainThread] */
internal class MainThreadDispatcher(private val driver: DriverVulkan) : CoroutineDispatcher() {
    override fun dispatch(context: CoroutineContext, block: Runnable) = driver.runOnMainThread { block.run() }
}

/**
 * A draw thread of the Vulkan backend. The Vulkan driver records all work on one thread, so the work of draw threads
 * runs on the main thread, between frames: coroutines launched on [dispatcher] draw with their own [drawer] as they do
 * on the draw threads of the OpenGL driver, but not at the same time as the main thread.
 */
class DrawThreadVulkan internal constructor(private val driver: DriverVulkan) : DrawThread {
    override val dispatcher: CoroutineDispatcher = MainThreadDispatcher(driver)

    /** the drawer of the thread, made the first time it is used, on the main thread */
    override val drawer: Drawer by lazy { Drawer(driver) }
}

/**
 * A resource thread of the Vulkan backend: [f] runs on the main thread between frames, which records all work of the
 * Vulkan driver, instead of on a thread of its own
 */
class ResourceThreadVulkan internal constructor(driver: DriverVulkan, f: () -> Unit) : ResourceThread {
    init {
        driver.runOnMainThread(f)
    }
}
