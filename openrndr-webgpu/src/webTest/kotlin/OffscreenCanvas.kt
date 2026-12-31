import js.promise.Promise
import js.promise.await
import org.openrndr.internal.Driver
import web.html.HTMLCanvasElement
import org.openrndr.webgpu.DriverWebGPU
import org.openrndr.webgpu.SurfaceWebGPU

/** set by karma.config.d/chrome.js where the canvas can not be drawn on, see there */
private fun offscreenByConfiguration(): Boolean = js(
    """(function () {
        var karma = window.__karma__ || (window.parent && window.parent.__karma__);
        return !!(karma && karma.config && karma.config.openrndrWebGPUOffscreen);
    })()"""
)

/**
 * Makes the tests draw on a texture instead of on the canvas where the configuration of Karma says so: on GitHub
 * Actions, where headless Chrome loses the device of WebGPU when it presents a canvas.
 */
fun useOffscreenCanvasWhereNeeded() {
    SurfaceWebGPU.offscreen = offscreenByConfiguration()
}

/** Gives up the device of the driver of a test, of which there would otherwise be one more with every test. */
fun closeDriver() {
    (Driver.driver as? DriverWebGPU)?.close()
    Driver.driver = null
}

/** the pixels of [canvas] as the browser shows them: red, green, blue and alpha bytes in rows from the top */
fun canvasPixels(canvas: HTMLCanvasElement): IntArray {
    val values = canvasPixelsJs(canvas)
    return IntArray(canvas.width * canvas.height * 4) { values(it) }
}

private fun canvasPixelsJs(canvas: HTMLCanvasElement): (Int) -> Int = js(
    """(function () {
        var copy = document.createElement('canvas');
        copy.width = canvas.width;
        copy.height = canvas.height;
        var context = copy.getContext('2d');
        context.drawImage(canvas, 0, 0);
        var data = context.getImageData(0, 0, canvas.width, canvas.height).data;
        return function (index) { return data[index]; };
    })()"""
)

/** suspends until the browser has shown a frame */
suspend fun nextFrame() {
    frame().await()
}

private fun frame(): Promise<JsAny?> =
    js("new Promise(function (resolve) { requestAnimationFrame(function () { resolve(null); }); })")
