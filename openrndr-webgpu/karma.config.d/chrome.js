// WebGPU needs a GPU process in headless Chrome: Metal on macOS, the SwiftShader software renderer on the CI runners.
if (process.platform === 'darwin') {
    config.set({
        customLaunchers: {
            ChromeHeadlessWithWebGPU: {
                base: 'Chrome',
                flags: [
                    '--headless=new',
                    '--use-angle=metal',
                    '--enable-unsafe-webgpu',
                    '--ignore-gpu-blocklist',
                    '--no-sandbox'
                ]
            }
        },
        browsers: ['ChromeHeadlessWithWebGPU']
    });
}

// Elsewhere, and on GitHub Actions: the software adapter. Without these flags headless Chrome has no WebGPU at all
// there, and every test would fail. Only Linux was tried.
if (process.platform !== 'darwin' || process.env.GITHUB_ACTIONS) {
    config.set({
        customLaunchers: {
            ChromeHeadlessWithWebGPU: {
                base: 'Chrome',
                // --use-angle=swiftshader and --enable-features=Vulkan, which other set-ups use, leave Chrome on Linux
                // without an answer to the request for an adapter. WebGL, which the comparison with WebGL needs, works
                // without them.
                // With these flags Chrome has a SwiftShader device in an arm64 Ubuntu container, but loses it as soon
                // as the texture of a canvas is asked for. The tests draw on a texture of their own instead, see
                // openrndrWebGPUOffscreen below. The runners of GitHub Actions run them with the same flags.
                flags: [
                    '--headless=new',
                    '--use-webgpu-adapter=swiftshader',
                    '--enable-unsafe-webgpu',
                    '--enable-unsafe-swiftshader',
                    '--no-sandbox',
                    '--disable-dev-shm-usage'
                ]
            }
        },
        browsers: ['ChromeHeadlessWithWebGPU']
    });
}

// Mocha fails a test after 2 seconds by default, and Karma gives up on a browser that is silent for 30. The tests that
// draw many scenes take minutes with the software renderer of the CI runners.
config.set({
    browserNoActivityTimeout: 600000,
    client: {
        // read by the tests, see OffscreenCanvas.kt
        openrndrWebGPUOffscreen: !!(process.platform !== 'darwin' || process.env.GITHUB_ACTIONS || process.env.OPENRNDR_WEBGPU_OFFSCREEN),
        mocha: {
            timeout: (process.platform !== 'darwin' || process.env.GITHUB_ACTIONS) ? 300000 : 30000
        }
    }
});
