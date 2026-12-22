package org.openrndr.events

expect class Event<T>(name: String = "<unnamed-event>", postpone: Boolean = false): AutoCloseable {
    /**
     * should message delivery be postponed? When true, [trigger] keeps messages until [deliver] is invoked, when false
     * [trigger] delivers them to the listeners right away
     */
    var postpone: Boolean

    val listeners: MutableList<(T) -> Unit>

    /**
     * the listeners that are removed after they received a message, added with [listenOnce]
     */
    val oneShotListeners: MutableList<(T) -> Unit>

    /**
     * does the event have [listeners] or [oneShotListeners]?
     */
    val hasListeners: Boolean

    /**
     * trigger the event
     *
     * When [postpone] is false [message] is delivered to the listeners immediately. When [postpone] is true it is kept
     * until [deliver] is invoked, unless the event has no listeners, then it is dropped.
     */
    fun trigger(message: T)

    /**
     * deliver the messages that were postponed by [trigger], in the order they were triggered
     *
     * Does nothing when [postpone] is false.
     */
    fun deliver()

    /**
     * add an event message listener
     * @param listener a function to be invoked when an event message is received
     * @return the [listener] that was passed in
     */
    fun listen(listener: (T) -> Unit): (T) -> Unit
    fun listen(listener: Event<T>): (T) -> Unit

    /**
     * cancel a listener
     */
    fun cancel(listener: (T) -> Unit)
    fun listenOnce(listener: (T) -> Unit): (T) -> Unit
    fun listenOnce(listener: Event<T>): (T) -> Unit

    override fun close()
}

/**
 * add listener to [Iterable] of [Event] entries
 */
fun <T : Any> Iterable<Event<T>>.listen(listener: (T) -> Unit): (T) -> Unit {
    for (e in this) {
        e.listen(listener)
    }
    return listener
}