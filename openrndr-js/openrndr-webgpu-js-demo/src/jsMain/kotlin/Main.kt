import org.openrndr.ApplicationBuilder
import org.openrndr.PresentationMode
import org.openrndr.application
import org.openrndr.preferredApplicationBaseFunc
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.Filter
import org.openrndr.draw.colorBuffer
import org.openrndr.draw.filterShaderFromCode
import org.openrndr.draw.isolatedWithTarget
import org.openrndr.draw.loadImageSuspend
import org.openrndr.draw.renderTarget
import org.openrndr.draw.shadeStyle
import org.openrndr.internal.Driver
import org.openrndr.math.Vector2
import org.openrndr.shape.Circle
import org.openrndr.shape.contour
import org.openrndr.webgl.ApplicationBaseWebGL
import org.openrndr.webgpu.DriverWebGPU
import kotlin.math.cos
import kotlin.math.sin

/**
 * Programs that are drawn with WebGPU, or with WebGL in a browser that has no WebGPU. The `program` query parameter
 * selects one, `index.html` links to them.
 */
private fun selectedProgramName(): String? =
    js("new URLSearchParams(window.location.search).get('program')") as? String

private fun selectedTarget(): String? =
    js("new URLSearchParams(window.location.search).get('target')") as? String

private fun selectedDriver(): String? =
    js("new URLSearchParams(window.location.search).get('driver')") as? String

/** what the bench program measured, for whoever looks at `window.openrndrBench` */
private fun publish(json: String): Unit = js("window.openrndrBench = JSON.parse(json)")

private fun publishImageLoad(milliseconds: Double, width: Int, height: Int): Unit =
    js("window.openrndrImageLoad = { milliseconds: milliseconds, width: width, height: height }")

/** the page of openrndr-web-demo, with a canvas for each of its ten programs */
private fun isPageOfPrograms(): Boolean = js("!!document.getElementById('openrndr-canvas-0')") as Boolean

private fun now(): Double = js("performance.now()") as Double

fun main() {
    val name = selectedProgramName()
    // `driver=webgl` draws with WebGL in a browser that has WebGPU, to compare the two
    if (selectedDriver() == "webgl") {
        preferredApplicationBaseFunc = ::ApplicationBaseWebGL
    }
    if (isPageOfPrograms()) {
        // the ten applications of openrndr-web-demo
        webDemo()
        return
    }
    // the programs of openrndr-common-demo make their application themselves
    when (name) {
        "common01" -> return entry_DemoCommon01()
        "common02" -> return entry_DemoCommon02()
        "commonShadeStyle" -> return entry_DemoDebugShadeStyle01()
    }
    application {
        when (name) {
            "image" -> imageDemo()
            "text" -> textDemo()
            "bench" -> benchDemo()
            "still" -> stillDemo()
            // the programs of openrndr-webgl-js-demo
            "webgl01" -> webGLDemo01()
            "webgl02" -> webGLDemo02()
            "webgl03" -> webGLDemo03()
            "webgl04" -> webGLDemo04()
            "webgl05" -> webGLDemo05()
            else -> shapesDemo()
        }
    }
}

/**
 * Many small draws in a frame: circles, rectangles, line strips and texts that are each drawn on their own. It
 * publishes the time between frames, the time the program takes to draw one, and what the WebGPU driver counted.
 */
private fun ApplicationBuilder.benchDemo() {
    program {
        var frames = 0
        var drawTime = 0.0
        var since = now()
        var submits = 0L
        var draws = 0L
        // `target=1` draws on a render target, which is then drawn on the canvas
        val target = if (selectedTarget() == "1") renderTarget(width, height) { colorBuffer(); depthBuffer() } else null
        extend {
            val start = now()
            target?.bind()
            drawer.clear(ColorRGBa.BLACK)
            drawer.stroke = null
            for (i in 0 until 1500) {
                drawer.fill = ColorRGBa((i % 7) / 6.0, (i % 11) / 10.0, (i % 13) / 12.0, 1.0)
                drawer.circle(
                    width * (0.5 + 0.45 * cos(i * 0.37 + seconds * 0.2)), height * (0.5 + 0.45 * sin(i * 0.61)), 6.0
                )
            }
            for (i in 0 until 300) {
                drawer.fill = ColorRGBa((i % 5) / 4.0, 0.5, (i % 3) / 2.0, 1.0)
                drawer.rectangle(20.0 + (i % 30) * 22.0, 20.0 + (i / 30) * 22.0, 18.0, 18.0)
            }
            drawer.fill = null
            drawer.stroke = ColorRGBa.WHITE
            for (i in 0 until 60) {
                drawer.lineStrip((0 until 20).map { Vector2(40.0 + it * 30.0, 300.0 + i * 6.0 + 10.0 * sin(it + seconds + i)) })
            }
            drawer.fill = ColorRGBa.YELLOW
            for (i in 0 until 20) {
                drawer.text("line of text $i", 700.0, 40.0 + i * 18.0)
            }
            if (target != null) {
                target.unbind()
                drawer.image(target.colorBuffer(0))
            }
            drawTime += now() - start
            frames++
            if (frames == 120) {
                val elapsed = now() - since
                val driver = Driver.instance as? DriverWebGPU
                val json = "{\"driver\": \"${if (driver != null) "webgpu" else "webgl"}\", " +
                        "\"frameIntervalMs\": ${elapsed / frames}, \"drawMs\": ${drawTime / frames}, " +
                        "\"submitsPerFrame\": ${driver?.let { (it.submitCount - submits) / frames.toDouble() }}, " +
                        "\"drawsPerFrame\": ${driver?.let { (it.drawCount - draws) / frames.toDouble() }}}"
                publish(json)
                submits = driver?.submitCount ?: 0L
                draws = driver?.drawCount ?: 0L
                frames = 0
                drawTime = 0.0
                since = now()
            }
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

/** Draws one frame and then nothing: what was drawn stays on the canvas. */
private fun ApplicationBuilder.stillDemo() {
    program {
        window.presentationMode = PresentationMode.MANUAL
        var frames = 0
        extend {
            frames++
            drawer.clear(ColorRGBa.fromHex("#008751"))
            drawer.fill = ColorRGBa.WHITE
            drawer.text("frame $frames, drawn once: click to draw again", 40.0, 60.0)
            drawer.circle(drawer.bounds.center, 100.0)
        }
        mouse.buttonDown.listen { window.requestDraw() }
    }
}
