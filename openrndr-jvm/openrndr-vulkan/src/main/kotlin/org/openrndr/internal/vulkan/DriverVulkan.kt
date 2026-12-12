@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package org.openrndr.internal.vulkan

import org.lwjgl.vulkan.VK10.VK_SAMPLE_COUNT_1_BIT
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.*
import java.nio.Buffer

private fun notImplemented(what: String): Nothing = TODO("Vulkan backend: $what is not implemented yet")

/**
 * The Vulkan backend of openrndr, a skeleton: it creates the [VulkanDevice] and reports its properties, everything
 * else is not implemented yet.
 */
class DriverVulkan(val device: VulkanDevice = VulkanDevice()) : Driver {

    override fun enableErrorChecking() {
    }

    override val contextID: Long
        get() = device.device.address()

    override val properties: DriverProperties by lazy {
        val limits = device.limits
        // the highest sample count of a bit mask of sample counts, VK_SAMPLE_COUNT_1_BIT is 1 sample
        fun maxSamples(counts: Int) = Integer.highestOneBit(counts or VK_SAMPLE_COUNT_1_BIT)
        DriverProperties(
            maxRenderTargetSamples = maxSamples(limits.framebufferColorSampleCounts),
            maxTextureSamples = maxSamples(limits.sampledImageColorSampleCounts),
            maxTextureSize = limits.maxImageDimension2D,
            hasComputeShaders = true,
            hasCommandBuffers = true,
            hasZeroToOneDepth = true
        )
    }

    override val shaderLanguage: ShaderLanguage = GLSL("450")

    override fun shaderConfiguration(type: ShaderType): String = "#version 450\n"

    override val shaderGenerators: ShaderGenerators
        get() = notImplemented("shader generators")

    override fun createShader(
        vsCode: String,
        tcsCode: String?,
        tesCode: String?,
        gsCode: String?,
        fsCode: String,
        name: String,
        session: Session?
    ): Shader {
        require(tcsCode == null && tesCode == null && gsCode == null) {
            "geometry and tessellation shaders are not supported by the Vulkan backend"
        }
        notImplemented("createShader")
    }

    override fun createComputeShader(code: String, name: String, session: Session?): ComputeShader =
        notImplemented("createComputeShader")

    override fun createShadeStyleManager(
        name: String,
        vsGenerator: (ShadeStructure) -> String,
        tcsGenerator: ((ShadeStructure) -> String)?,
        tesGenerator: ((ShadeStructure) -> String)?,
        gsGenerator: ((ShadeStructure) -> String)?,
        fsGenerator: (ShadeStructure) -> String,
        session: Session?
    ): ShadeStyleManager = notImplemented("createShadeStyleManager")

    override fun createComputeStyleManager(session: Session?): ComputeStyleManager =
        notImplemented("createComputeStyleManager")

    override fun createCommand(vertexCount: UInt, instanceCount: UInt, baseVertex: Int, baseInstance: UInt): Command =
        notImplemented("createCommand")

    override fun createIndexedCommand(
        vertexCount: UInt,
        instanceCount: UInt,
        firstIndex: UInt,
        baseVertex: Int,
        baseInstance: UInt
    ): IndexedCommand = notImplemented("createIndexedCommand")

    override fun createCommandBuffer(size: UInt, session: Session?): CommandBuffer<Command> =
        notImplemented("createCommandBuffer")

    override fun createIndexedCommandBuffer(size: UInt, session: Session?): CommandBuffer<IndexedCommand> =
        notImplemented("createIndexedCommandBuffer")

    override fun drawCommandBuffer(
        shader: Shader,
        commandBuffer: CommandBuffer<Command>,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        primitiveType: DrawPrimitive,
        commandCount: Int,
        commandBufferIndex: Int
    ): Unit = notImplemented("drawCommandBuffer")

    override fun drawIndexedCommandBuffer(
        shader: Shader,
        indexBuffer: IndexBuffer,
        commandBuffer: CommandBuffer<IndexedCommand>,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        primitiveType: DrawPrimitive,
        commandCount: Int,
        commandBufferIndex: Int
    ): Unit = notImplemented("drawIndexedCommandBuffer")

    override fun createRenderTarget(
        width: Int,
        height: Int,
        contentScale: Double,
        multisample: BufferMultisample,
        session: Session?
    ): RenderTarget = notImplemented("createRenderTarget")

    override fun createArrayCubemap(
        width: Int,
        layers: Int,
        format: ColorFormat,
        type: ColorType,
        levels: Int,
        session: Session?
    ): ArrayCubemap = notImplemented("createArrayCubemap")

    override fun createArrayTexture(
        width: Int,
        height: Int,
        layers: Int,
        format: ColorFormat,
        type: ColorType,
        levels: Int,
        session: Session?
    ): ArrayTexture = notImplemented("createArrayTexture")

    override fun createAtomicCounterBuffer(counterCount: Int, session: Session?): AtomicCounterBuffer =
        throw UnsupportedOperationException("atomic counter buffers are not supported by the Vulkan backend")

    override fun createColorBuffer(
        width: Int,
        height: Int,
        contentScale: Double,
        format: ColorFormat,
        type: ColorType,
        multisample: BufferMultisample,
        levels: Int,
        session: Session?
    ): ColorBuffer = notImplemented("createColorBuffer")

    override fun createDepthBuffer(
        width: Int,
        height: Int,
        format: DepthFormat,
        multisample: BufferMultisample,
        session: Session?
    ): DepthBuffer = notImplemented("createDepthBuffer")

    override fun createBufferTexture(
        elementCount: Int,
        format: ColorFormat,
        type: ColorType,
        session: Session?
    ): BufferTexture = throw UnsupportedOperationException("buffer textures are not supported by the Vulkan backend")

    override fun createCubemap(
        width: Int,
        format: ColorFormat,
        type: ColorType,
        levels: Int,
        session: Session?
    ): Cubemap = notImplemented("createCubemap")

    override fun createVolumeTexture(
        width: Int,
        height: Int,
        depth: Int,
        format: ColorFormat,
        type: ColorType,
        levels: Int,
        session: Session?
    ): VolumeTexture = notImplemented("createVolumeTexture")

    override fun createResourceThread(session: Session?, f: () -> Unit): ResourceThread =
        notImplemented("createResourceThread")

    override fun createDrawThread(session: Session?): DrawThread = notImplemented("createDrawThread")

    override fun clear(color: ColorRGBa): Unit = notImplemented("clear")

    override fun createDynamicVertexBuffer(format: VertexFormat, vertexCount: Int, session: Session?): VertexBuffer =
        notImplemented("createDynamicVertexBuffer")

    override fun createStaticVertexBuffer(format: VertexFormat, buffer: Buffer, session: Session?): VertexBuffer =
        notImplemented("createStaticVertexBuffer")

    override fun createDynamicIndexBuffer(elementCount: Int, type: IndexType, session: Session?): IndexBuffer =
        notImplemented("createDynamicIndexBuffer")

    override fun createShaderStorageBuffer(format: ShaderStorageFormat, session: Session?): ShaderStorageBuffer =
        notImplemented("createShaderStorageBuffer")

    override fun drawVertexBuffer(
        shader: Shader,
        vertexBuffers: List<VertexBuffer>,
        drawPrimitive: DrawPrimitive,
        vertexOffset: Int,
        vertexCount: Int,
        verticesPerPatch: Int
    ): Unit = notImplemented("drawVertexBuffer")

    override fun drawIndexedVertexBuffer(
        shader: Shader,
        indexBuffer: IndexBuffer,
        vertexBuffers: List<VertexBuffer>,
        drawPrimitive: DrawPrimitive,
        indexOffset: Int,
        indexCount: Int,
        verticesPerPatch: Int
    ): Unit = notImplemented("drawIndexedVertexBuffer")

    override fun drawInstances(
        shader: Shader,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        drawPrimitive: DrawPrimitive,
        vertexOffset: Int,
        vertexCount: Int,
        instanceOffset: Int,
        instanceCount: Int,
        verticesPerPatch: Int
    ): Unit = notImplemented("drawInstances")

    override fun drawIndexedInstances(
        shader: Shader,
        indexBuffer: IndexBuffer,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        drawPrimitive: DrawPrimitive,
        indexOffset: Int,
        indexCount: Int,
        instanceOffset: Int,
        instanceCount: Int,
        verticesPerPatch: Int
    ): Unit = notImplemented("drawIndexedInstances")

    override fun setState(drawStyle: DrawStyle): Unit = notImplemented("setState")

    override fun destroyContext(context: Long) {
    }

    override val fontImageMapManager: FontMapManager
        get() = notImplemented("fontImageMapManager")

    override val fontVectorMapManager: FontMapManager
        get() = notImplemented("fontVectorMapManager")

    override val activeRenderTarget: RenderTarget
        get() = notImplemented("activeRenderTarget")

    override fun finish() {
        org.lwjgl.vulkan.VK10.vkQueueWaitIdle(device.queue)
    }

    override fun memoryBarrier(barriers: Set<MemoryBarrier>): Unit = notImplemented("memoryBarrier")

    override fun createGpuTimer(): GpuTimer = UnsupportedGpuTimer()

    override fun internalShaderResource(resourceId: String): String = notImplemented("internalShaderResource")
}
