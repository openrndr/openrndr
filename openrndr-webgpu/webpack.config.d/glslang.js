// glslang-wasm imports the modules of Node.js with the node: scheme in code that only runs in Node.js, they are not
// bundled for browsers
const webpack = require('webpack');
config.plugins = config.plugins || [];
config.plugins.push(new webpack.NormalModuleReplacementPlugin(/^node:/, (resource) => {
    resource.request = resource.request.replace(/^node:/, '');
}));
config.resolve = config.resolve || {};
config.resolve.fallback = Object.assign({}, config.resolve.fallback, { module: false, fs: false, path: false, url: false });
