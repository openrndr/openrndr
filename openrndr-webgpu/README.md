# openrndr-webgpu

A graphics back-end for browsers that draws with WebGPU. It is new: see what is not supported below.

It is built on [Graphiks WebGPU](https://github.com/Graphiks-org/WebGPU), a Kotlin library for the WebGPU API, of
which it uses the browser implementation.

## Using it

Add the module to a Kotlin/JS or Kotlin/Wasm application, it brings `openrndr-application` and `openrndr-draw` with it:

```kotlin
kotlin {
    js { // or wasmJs
        browser { commonWebpackConfig { outputFileName = "program.js" } }
        binaries.executable()
    }
    sourceSets {
        jsMain { // or wasmJsMain, or webMain for both
            dependencies { implementation("org.openrndr:openrndr-webgpu:<version>") }
        }
    }
}
```

The page needs a canvas with the id `openrndr-canvas`, or the `canvasId` of the configuration, and the script:

```html
<canvas id="openrndr-canvas" tabindex="0" style="width: 100%; height: 100%"></canvas>
<script src="program.js"></script>
```

With the module in the build, `application { }` draws with WebGPU. In a browser that has no WebGPU, or no adapter for
it, the program is drawn with WebGL: the module brings `openrndr-webgl` with it.

The shaders of openrndr are written in GLSL, WebGPU takes WGSL. They are translated in the browser, by
[glslang](https://github.com/KhronosGroup/glslang) (through the `glslang-wasm` package) and
[naga](https://github.com/gfx-rs/wgpu/tree/trunk/naga) (through `naga-wasm`), both as WebAssembly, about 4 MB together
and 1.4 MB compressed. They are fetched when the first application of a page starts, and are shared by all
applications of the page.

Applications built with webpack need the configuration in
[webpack.config.d/glslang.js](webpack.config.d/glslang.js), which is not in the published module: put it in
`webpack.config.d/glslang.js` of the application. Without it webpack fails with
`Can't resolve 'glslang-wasm-module'`. It gives the module the Emscripten module of `glslang-wasm`, which the package
does not export, and leaves out the Node.js modules that it only uses in Node.js.

```js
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
```

Webpack puts the `.wasm` files of the translators and of harfbuzz next to the script, they are served with it.

[openrndr-webgpu-js-demo](../openrndr-js/openrndr-webgpu-js-demo) has programs to try, run it with
`./gradlew :openrndr-js:openrndr-webgpu-js-demo:jsBrowserDevelopmentRun`.
[openrndr-webgpu-wasmjs-demo](../openrndr-js/openrndr-webgpu-wasmjs-demo) has some of them as WebAssembly.

A production build of the programs of the demo is 1.4 MB of JavaScript, or 1.3 MB of WebAssembly with 0.1 MB of
JavaScript, next to the translators; a development build is 16 MB and 8 MB. Gradle does not build the development and
the production distribution of a module in one run, ask for them one after the other.

The application logs how long it took to set up and to draw its first frame. Translated shaders are kept in the
session storage of the page, so a page that is loaded again starts faster.

## What differs from WebGL

- Compute shaders and compute styles, shader storage buffers, image bindings, cubemaps drawn on, array textures, index
  buffers and 32 bit float color buffers work. A compute shader can write the vertices of a vertex buffer through
  `shaderStorageBufferView()`.
- A color buffer can not be read without waiting: `read` fails, `readSuspend` reads. The same holds for shader storage
  buffers, vertex buffers and index buffers: `ShaderStorageBufferWebGPU`, `VertexBufferWebGPU` and
  `IndexBufferWebGPU` have a `readSuspend`.
- A shader reads an index buffer as an array of `uint`, whatever the type of its indices is. Shade styles and compute
  styles do not declare index buffers, in no driver of openrndr: a shader that is written by hand does.
- Points are one pixel, whatever their size is set to.
- An sRGB color buffer, which is what `colorBuffer()` makes by default, can not be bound as an image. Images are
  `UINT8`, `FLOAT16` or `FLOAT32` color buffers, and are declared `readonly` or `writeonly` in the shader: WebGPU
  reads and writes one image only for a few formats with one channel.
- The canvas is multisampled when the configuration asks for it, with `multisample = WindowMultisample.SampleCount(4)`
  or `SystemDefault`: WebGPU has 4 samples for a pixel or 1. Without it the canvas is not multisampled, as a window
  on the JVM. The canvas of the WebGL application is always multisampled by the browser. The shapes of the drawer
  smooth their own edges either way.
- `ColorBuffer.copyTo` copies from and to multisampled color buffers by drawing, except for the copy that resolves one
  to a color buffer of its size and format.
- A uniform starts at the value of its declaration, as `uniform float gain = 1.0;`, when that is written with
  numbers and constructors: `vec3(1.0, 0.5, 0.2)`, `mat3(1.0)`, `float[2](0.5, 2.0)`. Another expression is left out
  with a warning, and the uniform starts at zero.
- A color attachment that the fragment shader has no output for is left as it is.
- An index buffer of 16 bit indices keeps its indices as 32 bit ones.
- Textures of integers are color buffers of format `R`, `RG` or `RGBa`, array textures and volume textures, with the
  8, 16 and 32 bit integer types. Shaders read them with `texelFetch` from `isampler2D`, `usampler2D`,
  `isampler2DArray`, `usampler2DArray`, `isampler3D` and `usampler3D`.
- `texelFetch` from an array texture and `textureSize` of one are rewritten, the translator only takes the first in
  one form and does not give the number of layers: that is a uniform the driver sets. It is done for a sampler
  uniform that is named in the call, not for a sampler that a function gets as a parameter.
  `imageLoad` and `imageStore` of an `image2DArray` are rewritten in the same way.
- An `imageCube` and an `imageCubeArray` are images of layers for WebGPU, which has no images of cubemaps: the
  positions are the same, with the side, or six times the cubemap plus the side, as the layer. `imageSize` of an
  `imageCubeArray` gives the number of sides of all cubemaps, not the number of cubemaps.
- Volume textures and array cubemaps have nothing to write them with in the interface of openrndr for the browser.
  They are drawn on through a render target, an array cubemap is copied to from a cubemap, and `VolumeTextureWebGPU`
  and `ArrayCubemapWebGPU` have `write` and `fill` of their own.
- A color buffer of format `RGB` is a texture with four channels of which the alpha is kept at 1, WebGPU has no
  textures with three. It takes as much memory as one of format `RGBa`.
- Color buffers of integers, and of 32 bit floats on devices without `float32-blendable`, are drawn on without
  blending.
- A canvas of which the size on the page follows the number of its pixels, one without a size in CSS, is given the
  size it has when the application starts as its size in CSS.
- The applications of a page draw with one driver and one device, each on its own canvas. What one program makes,
  another can draw: with the WebGL driver every canvas has a context of its own that shares nothing. The programs
  are set up next to each other, one that waits for an image does not hold up the others.
- Every application has sessions of its own: `Session.root` and `Session.active` are those of the program that is
  set up or drawn. Closing an application ends them, which destroys what its program and its drawer made, also when
  another program was still drawing it.
  What openrndr keeps per share group, as the default font and the images of fonts, is kept per application too.
  The coroutines of the program do not go on after that, and what the program draws in the rest of the frame in
  which it closed its own application is not drawn.
- The commands of a command buffer are each drawn with an indirect draw, WebGPU has no draw of several. A first
  instance other than 0 needs the `indirect-first-instance` feature of WebGPU, and the index of an instance in a
  shader then counts from that first instance. `read` gives the commands that were written, not what a compute
  shader made of them.
- Where a program leaves the canvas partly transparent the page shows through it, as with the canvas of WebGL.
- The driver executes draw pipelines itself, as the OpenGL and Vulkan drivers do: what a draw needs is prepared once,
  and an execution writes the values of its style, group and blocks to its uniforms without touching the style. A
  draw of a pipeline that is built again is prepared again. A compute pipeline is recorded in one compute pass.
- The uniforms of all draws that are recorded are written to the GPU in one call when they are submitted.
- A program is not drawn while its canvas is scrolled out of view, as with the WebGL application; set `drawOutOfView`
  in the configuration to draw it anyway.
- WebGPU does not fail the call that asks for something invalid, it reports the error a moment later. The driver logs
  every such error once. After `Driver.instance.enableErrorChecking()` it also fails, when the draws of a frame are
  submitted.

## What is not supported

WebGPU does not have these:

- geometry and tessellation shaders
- reading a color buffer or a shader storage buffer back without waiting: `readSuspend` waits for it
- wrap modes other than clamp to edge, repeat and mirrored repeat
- atomic counter buffers and buffer textures
- arrays of images
- resolving the depth of a multisampled render target
- drawing on all layers of a texture at once (`attachLayered`), which takes a geometry shader
- vertex attributes that are arrays
- an image of one layer of a volume texture: the volume texture is bound as an `image3D`
- cubemaps of integers in shaders: integers are read by the position of a pixel only, which a cubemap has not

These are not done yet:

- uniform blocks of shade styles; and vector font maps, which no driver of openrndr has

What is not supported fails with a message that says so.

## How shaders are rewritten

The GLSL that openrndr generates leaves bindings and locations to the compiler and has uniforms outside of blocks,
which WebGPU does not. `GlslRewriter` rewrites the declarations of a shader before it is translated: uniforms go into a
uniform block, those that are arrays or structs into a storage block, samplers are split into a texture and a sampler,
inputs and outputs get locations. It works on the
declarations at the top level of the source and follows `#ifdef`, `#ifndef` and `#if defined()`. Shaders that declare
things in other ways may not be rewritten correctly; the error of the translator then names the line.

## Tests

`./gradlew :openrndr-webgpu:jsBrowserTest :openrndr-webgpu:wasmJsBrowserTest` runs the tests in headless Chrome, as
JavaScript and as WebAssembly. They draw frames and compare the pixels
that are read back, and one of them compares what is drawn with WebGPU with what is drawn with WebGL.

Headless Chrome on Linux loses the device of its software WebGPU adapter when the texture of a canvas is asked for.
On GitHub Actions the tests therefore draw on a texture instead of on the canvas (`SurfaceWebGPU.offscreen`), and the
comparison with WebGL is left out. `OPENRNDR_WEBGPU_OFFSCREEN=true` does the same elsewhere.

With the software adapter the two suites are run one after the other: run together in an Ubuntu container, both
browsers stopped answering Karma halfway. Gradle runs them together when both are asked for in one build.
