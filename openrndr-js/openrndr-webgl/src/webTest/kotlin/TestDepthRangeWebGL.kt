@file:OptIn(ExperimentalWasmJsInterop::class)

import org.openrndr.color.ColorRGBa
import org.openrndr.draw.DepthRange
import org.openrndr.draw.isolatedWithTarget
import org.openrndr.draw.renderTarget
import org.openrndr.internal.Driver
import org.openrndr.webgl.ColorBufferWebGL
import org.openrndr.webgl.DriverWebGL
import web.gl.WebGL2RenderingContext
import web.gl.WebGLTexture
import kotlin.test.Test
import kotlin.test.assertEquals

/** reads the red byte of the pixel at ([x], [y]) of [texture] */
private fun readRed(context: WebGL2RenderingContext, texture: WebGLTexture, x: Int, y: Int): Int = js(
    """(() => {
        const framebuffer = context.createFramebuffer();
        const previous = context.getParameter(context.FRAMEBUFFER_BINDING);
        context.bindFramebuffer(context.FRAMEBUFFER, framebuffer);
        context.framebufferTexture2D(context.FRAMEBUFFER, context.COLOR_ATTACHMENT0, context.TEXTURE_2D, texture, 0);
        const pixel = new Uint8Array(4);
        context.readPixels(x, y, 1, 1, context.RGBA, context.UNSIGNED_BYTE, pixel);
        context.bindFramebuffer(context.FRAMEBUFFER, previous);
        context.deleteFramebuffer(framebuffer);
        return pixel[0];
    })()"""
)

/**
 * With a depth range of zero to one, geometry at a negative clip space depth is clipped, with the default range of
 * minus one to one it is drawn. Only where the browser has EXT_clip_control.
 */
class TestDepthRangeWebGL : AbstractApplicationTestFixture() {

    @Test
    fun negativeDepthsAreClippedInAZeroToOneDepthRange() {
        if (!Driver.instance.properties.hasZeroToOneDepth) return
        val context = (Driver.instance as DriverWebGL).context
        val target = renderTarget(16, 16, 1.0) { colorBuffer() }
        fun red(range: DepthRange): Int {
            program.drawer.isolatedWithTarget(target) {
                ortho(target)
                // every vertex ends up at a depth of -0.5 in normalized device coordinates
                projection = projection.copy(c2r2 = 0.0, c3r2 = -0.5)
                clear(ColorRGBa.BLACK)
                drawStyle.depthRange = range
                fill = ColorRGBa.RED
                stroke = null
                rectangle(0.0, 0.0, 16.0, 16.0)
            }
            return readRed(context, (target.colorBuffer(0) as ColorBufferWebGL).texture, 8, 8)
        }
        assertEquals(255, red(DepthRange.MINUS_ONE_TO_ONE), "minus one to one")
        assertEquals(0, red(DepthRange.ZERO_TO_ONE), "zero to one")
        // the range is reset for draws that don't ask for it
        assertEquals(255, red(DepthRange.MINUS_ONE_TO_ONE), "minus one to one again")
        target.colorBuffer(0).destroy()
        target.destroy()
    }
}
