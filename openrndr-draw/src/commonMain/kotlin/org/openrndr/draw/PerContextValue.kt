package org.openrndr.draw

import org.openrndr.internal.Driver
import kotlin.properties.ReadOnlyProperty
import kotlin.reflect.KProperty

/** the per context values, so that the driver can forget the values of a context it destroys */
private val perContextValues = mutableListOf<PerContextValue<*>>()

/**
 * A value that is made for each context the first time it is read there, for values that hold GPU resources such as
 * shaders and filters that belong to the context they were made in. The driver forgets the value of a context when it
 * destroys the context, the value is not destroyed: its resources were destroyed with the context.
 * @since 0.5.1
 */
class PerContextValue<T : Any>(private val create: () -> T) : ReadOnlyProperty<Any?, T> {
    private val values = mutableMapOf<Long, T>()

    init {
        perContextValues.add(this)
    }

    /** the value of the current context */
    val value: T
        get() = values.getOrPut(Driver.instance.contextID, create)

    override fun getValue(thisRef: Any?, property: KProperty<*>): T = value

    /** forgets the value of [context] */
    fun forget(context: Long) {
        values.remove(context)
    }
}

/**
 * A property whose value is made by [create] for each context, see [PerContextValue]
 * ```
 * val blur by perContext { BoxBlur().apply { untrack() } }
 * ```
 * @since 0.5.1
 */
fun <T : Any> perContext(create: () -> T): PerContextValue<T> = PerContextValue(create)

/**
 * Forgets the values of [context] of all [PerContextValue]s, called by the driver when it destroys [context]
 * @since 0.5.1
 */
fun forgetPerContextValues(context: Long) {
    for (value in perContextValues) {
        value.forget(context)
    }
}
