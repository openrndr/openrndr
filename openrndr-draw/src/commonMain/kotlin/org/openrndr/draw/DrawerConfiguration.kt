package org.openrndr.draw

import org.openrndr.platform.Platform
import org.openrndr.platform.PlatformType

/**
 * Drawer configuration
 */
object DrawerConfiguration {

    /**
     * Should vertex buffer optimizations be disabled.
     *
     * This can be configured by passing `-Dorg.openrndr.draw.vertex_buffer_optimizations=disable` to the JVM
     * @since openrndr 0.4.5
     */
    val disableVertexBufferOptimizations by lazy { Platform.property("org.openrndr.draw.vertex_buffer_optimizations") == "disable" }


    /**
     * Should vertex buffer optimizations be forcefully enabled
     *
     * This can be configured by passing `-Dorg.openrndr.draw.vertex_buffer_optimizations=force` to the JVM
     * @since openrndr 0.4.5
     */
    val forceVertexBufferOptimizations by lazy { Platform.property("org.openrndr.draw.vertex_buffer_optimizations") == "force" }


    /**
     * Should strokes of lines whose points are all corners be expanded by shaders, as 3D lines are, when the plane they
     * are drawn in is mapped to the target by a uniform scale. Otherwise, and for all other strokes, the strokes are
     * expanded on the CPU.
     *
     * This can be disabled by passing `-Dorg.openrndr.draw.shader_strokes=false` to the JVM, and set while a program
     * runs.
     */
    var shaderStrokes: Boolean
        get() = shaderStrokesSet ?: shaderStrokesDefault
        set(value) {
            shaderStrokesSet = value
        }
    private val shaderStrokesDefault by lazy { Platform.property("org.openrndr.draw.shader_strokes") != "false" }
    private var shaderStrokesSet: Boolean? = null

    /**
     * Determines whether the application should wait for GPU rendering to finish on macOS.
     *
     * The value is determined based on the platform type and the optional property
     * "org.openrndr.draw.wait_for_finish". If the platform is macOS and the
     * property is not explicitly set to "false", this variable will be `true`.
     *
     * This property is used to work around a drawing artifact in `ExpansionDrawer` on macOS/angle.
     */
    val waitForFinish by lazy {
        (Platform.type == PlatformType.MAC &&
        Platform.property("org.openrndr.draw.wait_for_finish") != "false")
    }

    /**
     * A hint for the number of vertex buffers to create in order to reduce pipeline stall
     *
     * This can be configured by passing `-Dorg.openrndr.draw.vertex_buffer_multi_buffer_hint=<count>` to the JVM, the
     * default value is 100.
     * @since openrndr 0.4.5
     */
    val vertexBufferMultiBufferHint by lazy {
        Platform.property("org.openrndr.draw.vertex_buffer_multi_buffer_hint")?.toIntOrNull() ?: 100
    }

    /**
     * The effective number of vertex buffers to create in order to reduce pipeline stall
     *
     * @see disableVertexBufferOptimizations
     * @see forceVertexBufferOptimizations
     * @see vertexBufferMultiBufferHint
     * @since openrndr 0.4.5
     */
    val vertexBufferMultiBufferCount by lazy {
        if (disableVertexBufferOptimizations) {
            1
        } else {
            if (forceVertexBufferOptimizations || Platform.type == PlatformType.MAC || Platform.type == PlatformType.BROWSER) {
                vertexBufferMultiBufferHint
            } else {
                1
            }
        }
    }
}