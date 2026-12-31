@file:OptIn(ExperimentalWasmJsInterop::class)

import org.openrndr.ApplicationBuilder
import org.openrndr.application
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.Filter
import org.openrndr.draw.colorBuffer
import org.openrndr.draw.filterShaderFromCode
import org.openrndr.draw.isolatedWithTarget
import org.openrndr.draw.loadImageSuspend
import org.openrndr.draw.renderTarget
import org.openrndr.draw.shadeStyle
import org.openrndr.math.Vector2
import org.openrndr.shape.Circle
import org.openrndr.shape.contour
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.math.cos
import kotlin.math.sin

/**
 * The programs of openrndr-webgpu-js-demo as WebAssembly: drawn with WebGPU, or with WebGL in a browser that has no
 * WebGPU. The `program` query parameter selects one, `index.html` links to them.
 */
private fun selectedProgramName(): String? = js("new URLSearchParams(window.location.search).get('program')")

private fun publishImageLoad(milliseconds: Double, width: Int, height: Int): Unit =
    js("{ window.openrndrImageLoad = { milliseconds: milliseconds, width: width, height: height }; }")

private fun now(): Double = js("performance.now()")

/** the page of openrndr-web-demo, with a canvas for each of its ten programs */
private fun isPageOfPrograms(): Boolean = js("!!document.getElementById('openrndr-canvas-0')")

fun main() {
    if (isPageOfPrograms()) {
        // the ten applications of openrndr-web-demo
        webDemo()
        return
    }
    val name = selectedProgramName()
    application {
        when (name) {
            "image" -> imageDemo()
            "text" -> textDemo()
            else -> shapesDemo()
        }
    }
}

/** Circles, lines and a contour, a rectangle with a shade style, and a circle that follows the mouse. */
private fun ApplicationBuilder.shapesDemo() {
    program {
        extend {
            drawer.clear(ColorRGBa.fromHex("#1d2b53"))
            val center = drawer.bounds.center

            drawer.fill = ColorRGBa.PINK
            drawer.stroke = ColorRGBa.WHITE
            drawer.strokeWeight = 2.0
            drawer.circles((0 until 12).map {
                val angle = it / 12.0 * 2.0 * kotlin.math.PI + seconds * 0.5
                Circle(center + Vector2(cos(angle), sin(angle)) * 200.0, 20.0 + 10.0 * cos(seconds + it))
            })

            drawer.shadeStyle = shadeStyle {
                fragmentTransform = """
                    vec2 p = c_boundsPosition.xy;
                    x_fill.rgb = vec3(p.x, p.y, 0.5 + 0.5 * sin(p_time + p.x * 12.0));
                """.trimIndent()
                parameter("time", seconds)
            }
            drawer.stroke = null
            drawer.rectangle(center.x - 100.0, center.y - 100.0, 200.0, 200.0)
            drawer.shadeStyle = null

            drawer.stroke = ColorRGBa.YELLOW
            drawer.strokeWeight = 6.0
            drawer.fill = null
            drawer.contour(contour {
                moveTo(center + Vector2(-300.0, 250.0))
                curveTo(center + Vector2(-100.0, 150.0 + 80.0 * sin(seconds)), center + Vector2(100.0, 350.0), center + Vector2(300.0, 250.0))
            })
            drawer.lineSegment(center + Vector2(-300.0, -260.0), center + Vector2(300.0, -260.0))

            drawer.fill = ColorRGBa.WHITE.opacify(0.6)
            drawer.stroke = ColorRGBa.BLACK
            drawer.strokeWeight = 1.0
            drawer.circle(mouse.position, 30.0)
        }
    }
}

/** A loaded image, the same image through a filter, and both drawn again from a render target. */
private fun ApplicationBuilder.imageDemo() {
    program {
        val loadStart = now()
        val image = loadImageSuspend("rgba-8_8_8_8.png")
        publishImageLoad(now() - loadStart, image.width, image.height)
        val filtered = colorBuffer(image.width, image.height)
        val waves = Filter(
            filterShaderFromCode(
                """
                in vec2 v_texCoord0;
                uniform sampler2D tex0;
                uniform float time;
                out vec4 o_color;
                void main() {
                    vec2 uv = v_texCoord0 + vec2(sin(v_texCoord0.y * 20.0 + time) * 0.02, 0.0);
                    vec4 c = texture(tex0, uv);
                    o_color = vec4(c.bgr, c.a);
                }
                """.trimIndent(), "waves"
            )
        )
        val target = renderTarget(256, 256) {
            colorBuffer()
            depthBuffer()
        }
        extend {
            waves.parameters["time"] = seconds
            waves.apply(image, filtered)

            drawer.isolatedWithTarget(target) {
                ortho(target)
                clear(ColorRGBa.BLACK)
                image(image, 0.0, 0.0, 128.0, 256.0)
                image(filtered, 128.0, 0.0, 128.0, 256.0)
                fill = null
                stroke = ColorRGBa.WHITE
                circle(128.0, 128.0, 100.0 + 20.0 * sin(seconds))
            }

            drawer.clear(ColorRGBa.fromHex("#333333"))
            drawer.image(image, 20.0, 20.0, 300.0, 300.0 * image.height / image.width)
            drawer.image(filtered, 340.0, 20.0, 300.0, 300.0 * image.height / image.width)
            drawer.image(target.colorBuffer(0), 660.0, 20.0)
        }
    }
}

/** Text with the default font, and the characters that are typed once the canvas has the focus. */
private fun ApplicationBuilder.textDemo() {
    program {
        var typed = ""
        keyboard.character.listen { typed = (typed + it.character).takeLast(40) }
        mouse.buttonDown.listen { application.requestFocus() }
        extend {
            drawer.clear(ColorRGBa.fromHex("#fff1e8"))
            drawer.fill = ColorRGBa.BLACK
            drawer.text("openrndr on WebGPU, ${(seconds * 10).toInt() / 10.0} s", 40.0, 60.0)
            drawer.text("click the canvas and type:", 40.0, 100.0)
            drawer.fill = ColorRGBa.fromHex("#ff004d")
            drawer.text(typed + "_", 40.0, 140.0)
        }
    }
}
