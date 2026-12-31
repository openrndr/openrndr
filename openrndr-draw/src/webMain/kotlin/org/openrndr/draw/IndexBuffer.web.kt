package org.openrndr.draw

import org.openrndr.internal.Driver

actual interface IndexBuffer: AutoCloseable {
    actual companion object {
        actual fun createDynamic(
            elementCount: Int,
            type: IndexType
        ): IndexBuffer {
            return Driver.instance.createDynamicIndexBuffer(elementCount, type, Session.active)
        }
    }

    actual val indexCount: Int
    actual val type: IndexType
    actual fun destroy()
    actual val session: Session?
}