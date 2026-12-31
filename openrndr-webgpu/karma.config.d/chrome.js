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

if (process.env.GITHUB_ACTIONS) {
    config.set({
        customLaunchers: {
            ChromeHeadlessWithWebGPU: {
                base: 'Chrome',
                // --use-angle=swiftshader and --enable-features=Vulkan, which other set-ups use, leave Chrome on Linux
                // without an answer to the request for an adapter. WebGL, which the comparison with WebGL needs, works
                // without them.
                // In an arm64 Ubuntu container these flags give a SwiftShader device, but every test that reads
                // pixels back still fails there: mapAsync is rejected as if the GPU process was lost. They have not
                // run on a GitHub runner yet.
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

config.set({
    client: {
        mocha: {
            timeout: 30000
        }
    }
});
