if (process.platform === 'darwin') {
    config.set({
        customLaunchers: {
            ChromeHeadlessWithWebGL: {
                base: 'Chrome',
                flags: [
                    '--headless=new',
                    '--use-gl=angle',
                    '--use-angle=metal',
                    '--enable-webgl',
                    '--enable-gpu-debugging',
                    '--enable-gpu-client-logging',
                    '--ignore-gpu-blocklist',
                    '--no-sandbox'
                ]
            }
        },
        browsers: ['ChromeHeadlessWithWebGL']
    });
}

if (process.env.GITHUB_ACTIONS) {
    config.set({
        customLaunchers: {
            ChromeHeadlessWithWebGL: {
                base: 'Chrome',
                flags: [
                    '--headless=new',
                    '--use-gl=angle',
                    '--use-angle=swiftshader',
                    '--enable-webgl',
                    '--enable-gpu-debugging',
                    '--enable-gpu-client-logging',
                    '--ignore-gpu-blocklist',
                    '--no-sandbox',
                    '--disable-dev-shm-usage'
                ]
            }
        },
        browsers: ['ChromeHeadlessWithWebGL']
    });
}

// Mocha fails a test after 2 seconds by default. Tests that start applications compile their shaders, which takes
// longer than that on the software renderer of the CI runners.
config.set({
    client: {
        mocha: {
            timeout: 30000
        }
    }
});
