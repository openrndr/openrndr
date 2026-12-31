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
                flags: [
                    '--headless=new',
                    '--use-angle=swiftshader',
                    '--use-webgpu-adapter=swiftshader',
                    '--enable-unsafe-webgpu',
                    '--enable-unsafe-swiftshader',
                    '--enable-features=Vulkan',
                    '--ignore-gpu-blocklist',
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
