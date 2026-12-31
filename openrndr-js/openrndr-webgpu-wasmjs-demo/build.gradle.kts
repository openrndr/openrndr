plugins {
    id("org.openrndr.convention.kotlin-multiplatform")
}

kotlin {
    wasmJs {
        browser {
            commonWebpackConfig {
                outputFileName = "openrndr-program.js"
            }
            binaries.executable()
        }
    }

    sourceSets {
        getByName("wasmJsMain") {
            // an image of the repository is served with the demos
            resources.srcDir(rootProject.file("data/images"))
            dependencies {
                implementation(project(":openrndr-application"))
                implementation(project(":openrndr-draw"))
                implementation(project(":openrndr-webgpu"))
                implementation(libs.kotlin.coroutines)
                implementation(libs.kotlin.logging)
            }
        }
    }
}

tasks.named<ProcessResources>("wasmJsProcessResources") {
    // only the image the demos show
    exclude("*16*.png", "*.jpg")
}
