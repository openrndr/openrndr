plugins {
    id("org.openrndr.convention.kotlin-multiplatform")
    id("org.openrndr.convention.kotlin-multiplatform-js")
}

// The back-end that draws the demo: webgpu, which falls back to WebGL in browsers without WebGPU, or webgl.
// Choose one with -Popenrndr.webDemo.backend=webgl, or with a line in gradle.properties
val backend = providers.gradleProperty("openrndr.webDemo.backend").getOrElse("webgpu")
val backendProject = when (backend) {
    "webgpu" -> ":openrndr-webgpu"
    "webgl" -> ":openrndr-js:openrndr-webgl"
    else -> error("openrndr.webDemo.backend is '$backend', it should be 'webgpu' or 'webgl'")
}

kotlin {
    js {
        browser {
            commonWebpackConfig {
                outputFileName = "openrndr-program.js"
                cssSupport {
                    enabled.set(true)
                }
            }
        }
        binaries.executable()
    }
    wasmJs {
        browser {
            commonWebpackConfig {
                outputFileName = "openrndr-program.js"
                cssSupport {
                    enabled.set(true)
                }
            }
            binaries.executable()
        }
    }

    sourceSets {
        getByName("webMain") {
            dependencies {
                implementation(project(":openrndr-application"))
                implementation(project(":openrndr-draw"))
                implementation(project(":openrndr-gl-common"))
                implementation(project(backendProject))
                implementation(libs.kotlin.coroutines)
                implementation(libs.kotlin.logging)
            }
        }
    }
}