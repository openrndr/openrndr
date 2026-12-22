package org.openrndr.events

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [Event.trigger] and [Event.deliver] with and without [Event.postpone], the same on every platform
 */
class TestEventPostpone {
    @Test
    fun triggerDeliversRightAwayWhenNotPostponed() {
        val event = Event<Int>()
        val received = mutableListOf<Int>()
        event.listen { received += it }
        event.trigger(1)
        assertEquals(listOf(1), received)
        event.deliver()
        assertEquals(listOf(1), received)
    }

    @Test
    fun postponedMessagesWaitForDeliver() {
        val event = Event<Int>(postpone = true)
        val received = mutableListOf<Int>()
        event.listen { received += it }
        event.trigger(1)
        event.trigger(2)
        assertEquals(emptyList(), received)
        event.deliver()
        assertEquals(listOf(1, 2), received)
        event.deliver()
        assertEquals(listOf(1, 2), received, "a message is delivered once")
    }

    @Test
    fun postponedMessagesWithoutListenersAreDropped() {
        val event = Event<Int>(postpone = true)
        val received = mutableListOf<Int>()
        event.trigger(1)
        event.listen { received += it }
        event.deliver()
        assertEquals(emptyList(), received)
    }

    @Test
    fun postponeCanBeChanged() {
        val event = Event<Int>()
        val received = mutableListOf<Int>()
        event.listen { received += it }
        event.postpone = true
        event.trigger(1)
        assertEquals(emptyList(), received)
        event.deliver()
        assertEquals(listOf(1), received)
        event.postpone = false
        event.trigger(2)
        assertEquals(listOf(1, 2), received)
    }

    @Test
    fun oneShotListenersReceiveOnePostponedMessage() {
        val event = Event<Int>(postpone = true)
        val received = mutableListOf<Int>()
        event.listenOnce { received += it }
        event.trigger(1)
        event.trigger(2)
        event.deliver()
        assertEquals(listOf(1), received)
    }

    @Test
    fun messagesTriggeredWhileDeliveringWaitForTheNextDeliver() {
        val event = Event<Int>(postpone = true)
        val received = mutableListOf<Int>()
        event.listen {
            received += it
            if (it < 3) event.trigger(it + 1)
        }
        event.trigger(1)
        event.deliver()
        assertEquals(listOf(1), received)
        event.deliver()
        assertEquals(listOf(1, 2), received)
    }
}
