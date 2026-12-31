// glslang-wasm imports the modules of Node.js with the node: scheme in code that only runs in Node.js, they are not
// bundled for browsers
const webpack = require('webpack');
config.plugins = config.plugins || [];
config.plugins.push(new webpack.NormalModuleReplacementPlugin(/^node:/, (resource) => {
    resource.request = resource.request.replace(/^node:/, '');
}));
config.resolve = config.resolve || {};
config.resolve.fallback = Object.assign({}, config.resolve.fallback, { module: false, fs: false, path: false, url: false });

// the Emscripten module of glslang-wasm, which the package does not export. openrndr-webgpu calls it directly to
// compile shaders without waiting for a promise.
const path = require('path');
config.resolve.alias = Object.assign({}, config.resolve.alias, {
    'glslang-wasm-module': path.join(path.dirname(require.resolve('glslang-wasm')), 'glslang.js')
});
