package org.openrndr.webgpu

import org.graphiks.webgpu.ArrayBuffer
import org.graphiks.webgpu.GPUBuffer
import org.graphiks.webgpu.GPUBufferUsage
import org.graphiks.webgpu.GPUMapMode
import org.graphiks.webgpu.descriptors.BufferDescriptor
import js.numbers.JsNumbers.toJsFloat
import js.numbers.JsNumbers.toJsInt
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.BufferPrimitiveType
import org.openrndr.draw.BufferReader
import org.openrndr.draw.BufferWriter
import org.openrndr.draw.ShaderStorageElement
import org.openrndr.draw.ShaderStoragePrimitive
import org.openrndr.draw.ShaderStorageStruct
import org.openrndr.math.*
import org.openrndr.draw.Session
import org.openrndr.draw.ShaderStorageBuffer
import org.openrndr.draw.ShaderStorageBufferShadow
import org.openrndr.draw.ShaderStorageFormat

/**
 * A buffer that shaders read and compute shaders write.
 *
 * What it holds can only be read with [readSuspend], the browser gives the contents of a buffer through a promise.
 */
class ShaderStorageBufferWebGPU internal constructor(
    private val driver: DriverWebGPU,
    override val format: ShaderStorageFormat,
    override val session: Session?,
    /** the buffer of a vertex buffer that this is a view of, see [VertexBufferWebGPU.shaderStorageBufferView] */
    viewOf: GPUBuffer?
) : ShaderStorageBuffer {
    constructor(driver: DriverWebGPU, format: ShaderStorageFormat, session: Session?) : this(driver, format, session, null)

    /**
     * the size of the buffer in bytes, a multiple of 4: that of the std430 layout that shaders see it in, in which
     * the elements of an array of vec3 are 16 bytes apart, where the size of the format has 12
     */
    val size = maxOf(4, (maxOf(format.size, std430Size(format)) + 3) / 4 * 4)

    /** the vertex buffer this is a view of */
    internal var owner: VertexBufferWebGPU? = null

    /** the index buffer this is a view of */
    internal var indexOwner: IndexBufferWebGPU? = null

    val buffer: GPUBuffer = viewOf ?: driver.device.createBuffer(
        BufferDescriptor(
            size.toULong(), GPUBufferUsage.Storage or GPUBufferUsage.CopyDst or GPUBufferUsage.CopySrc
        )
    )
    private val ownsBuffer = viewOf == null
    private var destroyed = false

    private fun write(data: ArrayBuffer, byteOffset: Int) {
        if (destroyed) return
        // a write happens before the draws that are recorded but not submitted yet
        driver.submit()
        driver.device.queue.writeBuffer(buffer, byteOffset.toULong(), data)
    }

    override fun write(source: FloatArray, byteOffset: Int) {
        require(byteOffset + source.size * 4 <= size) { "${source.size} floats do not fit in the buffer at $byteOffset" }
        write(ArrayBuffer.of(source), byteOffset)
    }

    override fun write(source: IntArray, byteOffset: Int) {
        require(byteOffset + source.size * 4 <= size) { "${source.size} integers do not fit in the buffer at $byteOffset" }
        write(ArrayBuffer.of(source), byteOffset)
    }

    override fun clear() = write(ArrayBuffer.of(IntArray(size / 4)), 0)

    /** Gives [read] the bytes from [byteOffset] of the buffer, once they are there. */
    private suspend fun readSuspend(byteOffset: Int, byteCount: Int, read: (ArrayBuffer) -> Unit) {
        require(byteOffset + byteCount <= size) { "$byteCount bytes are not in the buffer at $byteOffset" }
        readBufferSuspend(driver, buffer, byteOffset, byteCount, read)
    }

    /** Reads floats from the buffer, from [byteOffset], and suspends until they are there. */
    suspend fun readSuspend(target: FloatArray, byteOffset: Int = 0) =
        readSuspend(byteOffset, target.size * 4) { it.toFloatArray().copyInto(target) }

    /** Reads integers from the buffer, from [byteOffset], and suspends until they are there. */
    suspend fun readSuspend(target: IntArray, byteOffset: Int = 0) =
        readSuspend(byteOffset, target.size * 4) { it.toIntArray().copyInto(target) }

    override fun read(target: FloatArray, byteOffset: Int) =
        error("a buffer can not be read without waiting with WebGPU, use readSuspend")

    override fun read(target: IntArray, byteOffset: Int) =
        error("a buffer can not be read without waiting with WebGPU, use readSuspend")

    override val shadow: ShaderStorageBufferShadow by lazy { ShaderStorageBufferShadowWebGPU(this) }

    internal fun upload(data: js.typedarrays.Float32Array<js.buffer.ArrayBuffer>, offset: Int, size: Int) {
        if (size == 0) return
        driver.submit()
        driver.device.queue.writeBuffer(
            buffer, offset.toULong(), ArrayBuffer.wrap(data.buffer), (data.byteOffset + offset).toULong(), size.toULong()
        )
    }

    override fun put(elementOffset: Int, putter: BufferWriter.() -> Unit): Int {
        require(elementOffset == 0) { "a shader storage buffer is written from its start" }
        val writer = shadow.writer()
        writer.rewind()
        writer.putter()
        require(writer.position == size) {
            "incomplete members written (position: ${writer.position}, size: $size), likely violating the shader storage format $format"
        }
        shadow.upload(0, size)
        return 1
    }

    override fun copyTo(target: ShaderStorageBuffer, sourceOffset: Int, targetOffset: Int, sizeInBytes: Int) {
        target as ShaderStorageBufferWebGPU
        driver.submit()
        val encoder = driver.device.createCommandEncoder()
        encoder.copyBufferToBuffer(
            buffer, sourceOffset.toULong(), target.buffer, targetOffset.toULong(), sizeInBytes.toULong()
        )
        driver.device.queue.submit(listOf(encoder.finish()))
    }

    override fun destroy() {
        if (!destroyed) {
            destroyed = true
            driver.submit()
            driver.forgetTextures()
            if (ownsBuffer) buffer.close()
        }
        session?.untrack(this)
    }

    override fun close() = destroy()
}

/** where a value of a shader storage format is in the std430 layout, and how many numbers of 4 bytes it has */
private class Std430Slot(val offset: Int, val type: BufferPrimitiveType)

/** The size of [format] in the std430 layout. */
private fun std430Size(format: ShaderStorageFormat): Int {
    val last = std430Slots(format).lastOrNull() ?: return 0
    val alignment = format.elements.maxOfOrNull { it.alignmentInBytes() } ?: 4
    return (last.offset + last.type.sizeInBytes + alignment - 1) / alignment * alignment
}

/** The values of [format] in the order in which they are written, with their place in the std430 layout. */
private fun std430Slots(format: ShaderStorageFormat): List<Std430Slot> {
    val slots = mutableListOf<Std430Slot>()
    var offset = 0
    fun align(alignment: Int) {
        offset = (offset + alignment - 1) / alignment * alignment
    }
    fun add(elements: List<ShaderStorageElement>) {
        for (element in elements) {
            val alignment = element.alignmentInBytes()
            when (element) {
                is ShaderStoragePrimitive -> repeat(maxOf(1, element.arraySize)) {
                    align(alignment)
                    slots.add(Std430Slot(offset, element.type))
                    offset += element.type.sizeInBytes
                }

                is ShaderStorageStruct -> repeat(maxOf(1, element.arraySize)) {
                    align(alignment)
                    add(element.elements)
                    align(alignment)
                }
            }
        }
    }
    add(format.elements)
    return slots
}

/**
 * The values of a shader storage buffer in memory, in the std430 layout, which is where they are written before they
 * are uploaded.
 */
class ShaderStorageBufferShadowWebGPU(override val shaderStorageBuffer: ShaderStorageBufferWebGPU) : ShaderStorageBufferShadow {
    private val floats = js.typedarrays.Float32Array<js.buffer.ArrayBuffer>(shaderStorageBuffer.size / 4)
    private val ints = js.typedarrays.Int32Array<js.buffer.ArrayBuffer>(floats.buffer)
    private val slots = std430Slots(shaderStorageBuffer.format)

    override fun upload(offset: Int, size: Int) = shaderStorageBuffer.upload(floats, offset, size)
    override fun download() = error("a buffer can not be read without waiting with WebGPU, use readSuspend")
    override fun writer(): BufferWriter = Writer()
    override fun reader(): BufferReader = error("a buffer can not be read without waiting with WebGPU, use readSuspend")

    override fun destroy() {
    }

    override fun close() {
    }

    /** writes the values of the format one after the other, each in its place in the layout */
    private inner class Writer : BufferWriter() {
        private var index = 0

        private fun slot(): Std430Slot =
            slots.getOrNull(index++) ?: error("more values are written than the shader storage format has")

        private fun floats(vararg values: Float) {
            val offset = slot().offset / 4
            for (i in values.indices) floats[offset + i] = values[i].toJsFloat()
        }

        private fun ints(vararg values: Int) {
            val offset = slot().offset / 4
            for (i in values.indices) ints[offset + i] = values[i].toJsInt()
        }

        override var position: Int
            get() = if (index >= slots.size) shaderStorageBuffer.size else slots[index].offset
            set(_) = unsupported("moving in a shader storage buffer")
        override var positionElements: Int
            get() = 0
            set(value) = require(value == 0) { "a shader storage buffer is written from its start" }

        override fun rewind() {
            index = 0
        }

        override fun write(v: Byte) = error("only 32 bit types")
        override fun write(v: Short) = error("only 32 bit types")
        override fun write(v: Float) = floats(v)
        override fun write(x: Float, y: Float) = floats(x, y)
        override fun write(x: Float, y: Float, z: Float) = floats(x, y, z)
        override fun write(x: Float, y: Float, z: Float, w: Float) = floats(x, y, z, w)
        override fun write(v: Vector2) = floats(v.x.toFloat(), v.y.toFloat())
        override fun write(v: Vector3) = floats(v.x.toFloat(), v.y.toFloat(), v.z.toFloat())
        override fun write(v: Vector4) = floats(v.x.toFloat(), v.y.toFloat(), v.z.toFloat(), v.w.toFloat())
        override fun write(v: ColorRGBa) = floats(v.r.toFloat(), v.g.toFloat(), v.b.toFloat(), v.alpha.toFloat())
        override fun write(v: Int) = ints(v)
        override fun write(v: UInt) = ints(v.toInt())
        override fun write(v: IntVector2) = ints(v.x, v.y)
        override fun write(v: IntVector3) = ints(v.x, v.y, v.z)
        override fun write(v: IntVector4) = ints(v.x, v.y, v.z, v.w)

        // the columns of a mat3 are aligned as a vec4
        override fun write(v: Matrix33) = floats(
            v.c0r0.toFloat(), v.c0r1.toFloat(), v.c0r2.toFloat(), 0f,
            v.c1r0.toFloat(), v.c1r1.toFloat(), v.c1r2.toFloat(), 0f,
            v.c2r0.toFloat(), v.c2r1.toFloat(), v.c2r2.toFloat(), 0f
        )

        override fun write(v: Matrix44) = floats(
            v.c0r0.toFloat(), v.c0r1.toFloat(), v.c0r2.toFloat(), v.c0r3.toFloat(),
            v.c1r0.toFloat(), v.c1r1.toFloat(), v.c1r2.toFloat(), v.c1r3.toFloat(),
            v.c2r0.toFloat(), v.c2r1.toFloat(), v.c2r2.toFloat(), v.c2r3.toFloat(),
            v.c3r0.toFloat(), v.c3r1.toFloat(), v.c3r2.toFloat(), v.c3r3.toFloat()
        )

        override fun write(a: FloatArray, offset: Int, size: Int) {
            for (i in offset until offset + size) floats(a[i])
        }
    }
}

/**
 * Gives [read] [byteCount] bytes of [buffer] from [byteOffset], once they are there: what is recorded is submitted, the
 * bytes are copied to a buffer that can be read, and the browser gives its contents through a promise.
 */
internal suspend fun readBufferSuspend(
    driver: DriverWebGPU, buffer: GPUBuffer, byteOffset: Int, byteCount: Int, read: (ArrayBuffer) -> Unit
) {
    driver.submit()
    val staging = driver.device.createBuffer(
        BufferDescriptor(byteCount.toULong(), GPUBufferUsage.CopyDst or GPUBufferUsage.MapRead)
    )
    val encoder = driver.device.createCommandEncoder()
    encoder.copyBufferToBuffer(buffer, byteOffset.toULong(), staging, 0uL, byteCount.toULong())
    driver.device.queue.submit(listOf(encoder.finish()))
    staging.mapAsync(GPUMapMode.Read).getOrThrow()
    read(staging.getMappedRange())
    staging.unmap()
    staging.close()
}
