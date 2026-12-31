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
