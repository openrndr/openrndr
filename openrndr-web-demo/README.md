### Running the demo in the browser

#### Development run

Fast build, unoptimized binary.

```
# JavaScript
./gradlew openrndr-web-demo:jsBrowserDevelopmentRun -t

or

# Wasm 
./gradlew openrndr-web-demo:wasmJsBrowserDevelopmentRun -t
```

#### Production run

Slower build, optimized binary.

```
# JavaScript
./gradlew openrndr-web-demo:jsBrowserProductionRun -t

or

# Wasm 
./gradlew openrndr-web-demo:wasmJsBrowserProductionRun -t
```

#### Export

Export a runnable web application into `build/dist/`. 

```
# JavaScript
./gradlew jsBrowserDistribution

or

# Wasm
./gradlew wasmJsBrowserDistribution
```

The source code of the programs is under `src/webMain/kotlin/`, the HTML template at `src/webMain/resources/index.html`.

### Choosing between WebGPU and WebGL

The demo draws with WebGPU, using [openrndr-webgpu](../openrndr-webgpu). In a browser without WebGPU it draws with
WebGL, and the console has the warning `WebGPU is not available`.

To build it with the WebGL back-end only, set the Gradle property `openrndr.webDemo.backend` to `webgl`. It works with
all commands above:

```
./gradlew openrndr-web-demo:jsBrowserDevelopmentRun -t -Popenrndr.webDemo.backend=webgl
```

To keep the choice, put `openrndr.webDemo.backend=webgl` in `gradle.properties` of the repository or of your Gradle user
home. The default is `webgpu`. The programs are the same for both: `application { }` uses the back-end that is in the
build.

To see which one is used, run this in the console of the browser. It gives a `GPUCanvasContext` with WebGPU, and `null`
with WebGL:

```js
document.getElementById("openrndr-canvas-0").getContext("webgpu")
```

[webpack.config.d/glslang.js](webpack.config.d/glslang.js) is a copy of the file in `openrndr-webgpu`, which
applications that use that module need.
