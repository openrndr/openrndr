package org.openrndr.awt

import org.openrndr.Program
import org.openrndr.internal.gl3.ProgramRenderTargetGL3
import org.openrndr.internal.gl3.glViewport
import java.awt.Canvas
import java.awt.Component
import java.awt.Container
import java.awt.Window
import javax.swing.JRootPane

/**
 * A canvas that OPENRNDR draws in
 */
internal interface CanvasSurface {
    /** the AWT component of the surface */
    val canvas: Canvas

    /** the width of the surface in pixels */
    val pixelWidth: Int

    /** the height of the surface in pixels */
    val pixelHeight: Int

    /**
     * Makes the context of the surface current, runs [frame] and presents the frame. Must be called from the render
     * thread.
     * @return false when the surface could not be drawn, because it is not showing or has no size
     */
    fun render(frame: () -> Unit): Boolean

    /**
     * Makes the render target of [program] on this surface the one that is drawn to, at the size of the surface. The
     * target is made the first time. Called in the frame of [render], after the sizes of the program are set.
     */
    fun bindTarget(program: Program)

    /** releases the render target of the program, which has ended. Called in the frame of [render] */
    fun destroyTarget() {}
}

/** the render target of a program on a canvas that is drawn with OpenGL or OpenGL ES */
internal class TargetGL {
    private var target: ProgramRenderTargetGL3? = null

    fun bind(program: Program, pixelWidth: Int, pixelHeight: Int) {
        val target = target ?: ProgramRenderTargetGL3(program).also { target = it }
        target.bind()
        glViewport(0, 0, pixelWidth, pixelHeight)
    }
}

/**
 * The bounds of [canvas] in the coordinates of the layer of its window: y up, relative to the root pane, or to the
 * content of the window when the canvas is not in a root pane.
 *
 * The component tree is read without the AWT tree lock, the render thread must not take it, see lwjgl3-awt's
 * PlatformMacOSXGLCanvas.getLayerBounds.
 */
internal fun layerBounds(canvas: Canvas): IntArray {
    var x = 0
    var y = 0
    var child: Component = canvas
    var parent: Container? = canvas.parent
    while (parent != null) {
        x += child.x
        y += child.y
        if (parent is JRootPane) {
            return intArrayOf(x, parent.height - y - canvas.height, canvas.width, canvas.height)
        }
        if (parent is Window) {
            val insets = parent.insets
            val contentHeight = parent.height - insets.top - insets.bottom
            return intArrayOf(x - insets.left, contentHeight - (y - insets.top) - canvas.height, canvas.width, canvas.height)
        }
        child = parent
        parent = parent.parent
    }
    return intArrayOf(0, 0, canvas.width, canvas.height)
}
