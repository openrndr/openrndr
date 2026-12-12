package org.openrndr.internal

import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.math.*
import java.nio.Buffer

import java.nio.ByteBuffer
import java.nio.ByteOrder

private fun ByteBuffer.alignTo(alignment: Int) {
    if (position().mod(alignment) != 0) {
        position(position() + alignment - (position().mod(alignment)))
    }
}


/**
 * A [BufferWriter] that writes to a [ByteBuffer] in native order, it is shared by the drivers. With an
 * [elementIterator] it checks the written values against the elements of a shader storage format and aligns structs.
 */
class ByteBufferWriter(
    val buffer: ByteBuffer,
    val elementSize: Int = 1,
    val alignment: BufferAlignment,
    val elementIterator: Iterator<ShaderStorageElement>?

) : BufferWriter() {
    init {
        buffer.order(ByteOrder.nativeOrder())
    }

    /** a float view of the whole buffer, float arrays are copied through it in bulk */
    private val floatView by lazy(LazyThreadSafetyMode.NONE) {
        val bytes = buffer.duplicate().order(ByteOrder.nativeOrder())
        (bytes as Buffer).limit(bytes.capacity())
        (bytes as Buffer).position(0)
        bytes.asFloatBuffer()
    }

    /**
     * Processes the next element in the `elementIterator` based on the specified `BufferPrimitiveType`.
     * Aligns buffer position if necessary and validates type consistency. Recursively processes
     * nested structures when encountered.
     *
     * @param type The expected type of the next buffer primitive, represented as a `BufferPrimitiveType`.
     */
    private fun next(type: BufferPrimitiveType) {
        if (elementIterator != null) {
            val element = elementIterator.next()
            when (element) {
                is ShaderStoragePrimitive -> {
                    require(element.type == type) {
                        "Type mismatch in ShaderStoragePrimitive: expected '${element.type}', but received '${type}'."
                    }
                }

                is ShaderStorageStruct -> {
                    if (buffer.position().mod(element.alignmentInBytes()) != 0) {
                        buffer.position(
                            buffer.position() + element.alignmentInBytes() - (buffer.position().mod(element.alignmentInBytes()))
                        )
                    }
                    next(type)
                }
            }
        }
    }

    override fun copyBuffer(sourceBuffer: ByteBuffer, sourceOffset: Int, sourceSizeInBytes: Int) {
        require(sourceBuffer.isDirect) {
            "can only copy from direct buffers"
        }
        (sourceBuffer as Buffer).limit(sourceBuffer.capacity())
        (sourceBuffer as Buffer).position(sourceOffset)
        (sourceBuffer as Buffer).limit(sourceOffset + sourceSizeInBytes)
        buffer.put(sourceBuffer)
        (sourceBuffer as Buffer).limit(sourceBuffer.capacity())
    }

    override fun write(v: Byte) {
        require(alignment == BufferAlignment.NONE && elementIterator == null)
        buffer.put(v)
    }

    override fun write(v: Short) {
        require(alignment == BufferAlignment.NONE && elementIterator == null)
        buffer.putShort(v)
    }

    override fun write(v: Int) {
        if (alignment == BufferAlignment.STD430) {
            buffer.alignTo(4)
        }
        next(BufferPrimitiveType.INT32)
        buffer.putInt(v)
    }

    override fun write(v: UInt) {
        if (alignment == BufferAlignment.STD430) {
            buffer.alignTo(4)
        }
        next(BufferPrimitiveType.UINT32)
        buffer.putInt(v.toInt())
    }

    override fun write(v: IntVector2) {
        if (alignment == BufferAlignment.STD430) {
            buffer.alignTo(8)
        }
        next(BufferPrimitiveType.VECTOR2_INT32)
        buffer.putInt(v.x)
        buffer.putInt(v.y)
    }

    override fun write(v: IntVector3) {
        if (alignment == BufferAlignment.STD430) {
            buffer.alignTo(16)
        }
        next(BufferPrimitiveType.VECTOR3_INT32)
        buffer.putInt(v.x)
        buffer.putInt(v.y)
        buffer.putInt(v.z)
    }

    override fun write(v: IntVector4) {
        if (alignment == BufferAlignment.STD430) {
            buffer.alignTo(16)
        }
        next(BufferPrimitiveType.VECTOR4_INT32)
        buffer.putInt(v.x)
        buffer.putInt(v.y)
        buffer.putInt(v.z)
        buffer.putInt(v.w)
    }

    override fun write(a: FloatArray, offset: Int, size: Int) {
        if (alignment == BufferAlignment.STD430) {
            buffer.alignTo(4)
        }
        val position = buffer.position()
        if (position % 4 == 0) {
            val view = floatView
            (view as Buffer).position(position / 4)
            view.put(a, offset, size)
        } else {
            for (i in offset until offset + size) {
                buffer.putFloat(position + (i - offset) * 4, a[i])
            }
        }
        (buffer as Buffer).position(position + size * 4)
    }

    override fun write(v: Vector3) {
        if (alignment == BufferAlignment.STD430) {
            buffer.alignTo(16)
        }
        next(BufferPrimitiveType.VECTOR3_FLOAT32)
        buffer.putFloat(v.x.toFloat())
        buffer.putFloat(v.y.toFloat())
        buffer.putFloat(v.z.toFloat())
    }

    override fun write(v: Vector2) {
        if (alignment == BufferAlignment.STD430) {
            buffer.alignTo(8)
        }
        next(BufferPrimitiveType.VECTOR2_FLOAT32)
        buffer.putFloat(v.x.toFloat())
        buffer.putFloat(v.y.toFloat())
    }

    override fun write(v: Vector4) {
        if (alignment == BufferAlignment.STD430) {
            buffer.alignTo(16)
        }
        next(BufferPrimitiveType.VECTOR4_FLOAT32)
        buffer.putFloat(v.x.toFloat())
        buffer.putFloat(v.y.toFloat())
        buffer.putFloat(v.z.toFloat())
        buffer.putFloat(v.w.toFloat())
    }

    override fun write(v: Matrix33) {
        if (alignment == BufferAlignment.STD430) {
            buffer.alignTo(16)
        }

        next(BufferPrimitiveType.MATRIX33_FLOAT32)
        buffer.putFloat(v.c0r0.toFloat())
        buffer.putFloat(v.c0r1.toFloat())
        buffer.putFloat(v.c0r2.toFloat())
        if (alignment == BufferAlignment.STD430) {
            buffer.alignTo(16)
        }
        buffer.putFloat(v.c1r0.toFloat())
        buffer.putFloat(v.c1r1.toFloat())
        buffer.putFloat(v.c1r2.toFloat())
        if (alignment == BufferAlignment.STD430) {
            buffer.alignTo(16)
        }
        buffer.putFloat(v.c2r0.toFloat())
        buffer.putFloat(v.c2r1.toFloat())
        buffer.putFloat(v.c2r2.toFloat())
    }

    override fun write(v: Matrix44) {
        if (alignment == BufferAlignment.STD430) {
            buffer.alignTo(16)
        }
        next(BufferPrimitiveType.MATRIX44_FLOAT32)
        buffer.putFloat(v.c0r0.toFloat())
        buffer.putFloat(v.c0r1.toFloat())
        buffer.putFloat(v.c0r2.toFloat())
        buffer.putFloat(v.c0r3.toFloat())

        buffer.putFloat(v.c1r0.toFloat())
        buffer.putFloat(v.c1r1.toFloat())
        buffer.putFloat(v.c1r2.toFloat())
        buffer.putFloat(v.c1r3.toFloat())

        buffer.putFloat(v.c2r0.toFloat())
        buffer.putFloat(v.c2r1.toFloat())
        buffer.putFloat(v.c2r2.toFloat())
        buffer.putFloat(v.c2r3.toFloat())

        buffer.putFloat(v.c3r0.toFloat())
        buffer.putFloat(v.c3r1.toFloat())
        buffer.putFloat(v.c3r2.toFloat())
        buffer.putFloat(v.c3r3.toFloat())
    }

    override fun write(v: Float) {
        if (alignment == BufferAlignment.STD430) {
            buffer.alignTo(4)
        }
        next(BufferPrimitiveType.FLOAT32)
        buffer.putFloat(v)
    }

    override fun write(x: Float, y: Float, z: Float) {
        if (alignment == BufferAlignment.STD430) {
            buffer.alignTo(16)
        }
        next(BufferPrimitiveType.VECTOR3_FLOAT32)
        buffer.putFloat(x)
        buffer.putFloat(y)
        buffer.putFloat(z)
    }

    override fun write(x: Float, y: Float, z: Float, w: Float) {
        if (alignment == BufferAlignment.STD430) {
            buffer.alignTo(16)
        }
        next(BufferPrimitiveType.VECTOR4_FLOAT32)
        buffer.putFloat(x)
        buffer.putFloat(y)
        buffer.putFloat(z)
        buffer.putFloat(w)
    }

    override fun write(x: Float, y: Float) {
        if (alignment == BufferAlignment.STD430) {
            buffer.alignTo(8)
        }
        next(BufferPrimitiveType.VECTOR2_FLOAT32)
        buffer.putFloat(x)
        buffer.putFloat(y)
    }

    override fun write(v: ColorRGBa) {
        if (alignment == BufferAlignment.STD430) {
            buffer.alignTo(16)
        }
        next(BufferPrimitiveType.VECTOR4_FLOAT32)
        buffer.putFloat(v.r.toFloat())
        buffer.putFloat(v.g.toFloat())
        buffer.putFloat(v.b.toFloat())
        buffer.putFloat(v.alpha.toFloat())
    }

    override var position: Int
        get() = (buffer as Buffer).position()
        set(value) {
            (buffer as Buffer).position(value)
        }

    override var positionElements: Int
        get() = (buffer as Buffer).position() / elementSize
        set(value) {
            (buffer as Buffer).position(value * elementSize)
        }

    override fun rewind() {
        (buffer as Buffer).rewind()
    }
}