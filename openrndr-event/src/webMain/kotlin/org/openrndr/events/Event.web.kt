package org.openrndr.events

import io.github.oshai.kotlinlogging.KotlinLogging


private val logger = KotlinLogging.logger {}

actual class Event<T> actual constructor(val name: String, actual var postpone: Boolean): AutoCloseable {
    actual val listeners: MutableList<(T) -> Unit> = mutableListOf()
    actual val oneShotListeners: MutableList<(T) -> Unit> = mutableListOf()

    actual val hasListeners: Boolean
        get() = listeners.isNotEmpty() || oneShotListeners.isNotEmpty()
    private val messages = mutableListOf<T>()

    actual fun trigger(message: T) {
        if (!postpone) {
            deliverMessage(message)
        } else if (hasListeners) {
            messages.add(message)
        }
    }

    actual fun deliver() {
        if (postpone && messages.isNotEmpty()) {
            val copy = messages.toList()
            messages.clear()
            copy.forEach { deliverMessage(it) }
        }
    }

    private fun deliverMessage(message: T) {
        listeners.forEach { l ->
            try {
                l(message)
            } catch (e: Exception) {
                logger.error { "Exception thrown in listener ('${name}'): ${e::class.simpleName}; '${e.message}'" }
                throw e
            }
        }
        oneShotListeners.forEach { l ->
            try {
                l(message)
            } catch (e: Exception) {
                logger.error { "Exception thrown in one-shot listener ('${name}'): ${e::class.simpleName}; '${e.message}'" }
                throw e
            }
        }
        oneShotListeners.clear()
    }

    /**
     * add an event message listener
     * @param listener a function to be invoked when an event message is received
     * @return the [listener] that was passed in
     */
    actual fun listen(listener: (T) -> Unit): (T) -> Unit {
        listeners.add(listener)
        return listener
    }

    actual fun listen(listener: Event<T>): (T) -> Unit {
        val listenFunction = { m: T -> listener.trigger(m) }
        listeners.add(listenFunction)
        return listenFunction
    }

    /**
     * cancel a listener
     */
    actual fun cancel(listener: (T) -> Unit) {
        listeners.remove(listener)
        oneShotListeners.remove(listener)
    }

    actual fun listenOnce(listener: (T) -> Unit): (T) -> Unit {
        oneShotListeners.add(listener)
        return listener
    }

    actual fun listenOnce(listener: Event<T>): (T) -> Unit {
        val listenFunction = { m: T -> listener.trigger(m) }
        oneShotListeners.add(listenFunction)
        return listenFunction
    }

    actual override fun close() {
        messages.clear()
        oneShotListeners.clear()
        listeners.clear()
    }

}
