plugins {
    id("org.openrndr.convention.kotlin-multiplatform-js")
    id("org.openrndr.convention.publish-multiplatform")
}

kotlin {
    sourceSets {
        getByName("webMain") {
            dependencies {
                api(project(":openrndr-application"))
                api(project(":openrndr-draw"))
                implementation(project(":openrndr-gl-common"))
                // the application that draws without WebGPU, which ApplicationWebGPU gives; and the buffer writer and the
                // keyboard driver, which do not depend on WebGL
                api(project(":openrndr-js:openrndr-webgl"))
                implementation(project(":openrndr-js:openrndr-image-driver-browser"))
                implementation(project(":openrndr-js:openrndr-fontdriver-harfbuzzjs"))
                implementation(project(":openrndr-js:openrndr-textshapingdriver-harfbuzzjs"))
                api(libs.webgpu.browser)
                implementation(libs.webgpu.descriptors)
                implementation(libs.kotlin.coroutines)
                implementation(libs.kotlin.js)
                // the canvas of ApplicationWebGPU and SurfaceWebGPU
                api(libs.kotlin.browser)
                implementation(libs.kotlin.web)
            }
        }
        // the translators of GLSL to WGSL
        getByName("jsMain") {
            dependencies {
                implementation(npm("glslang-wasm", libs.versions.glslangWasm.get()))
                implementation(npm("naga-wasm", libs.versions.nagaWasm.get()))
            }
        }
        getByName("wasmJsMain") {
            dependencies {
                implementation(npm("glslang-wasm", libs.versions.glslangWasm.get()))
                implementation(npm("naga-wasm", libs.versions.nagaWasm.get()))
            }
        }
        getByName("webTest") {
            dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.kotlin.coroutines.test)
                implementation(project(":openrndr-filter"))
            }
        }
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest>().configureEach {
    failOnNoDiscoveredTests = false
}

// the tests need a browser
tasks.named("jsNodeTest") {
    enabled = false
}

tasks.named("wasmJsNodeTest") {
    enabled = false
}
