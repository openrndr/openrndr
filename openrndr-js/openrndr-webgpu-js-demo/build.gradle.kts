plugins {
    id("org.openrndr.convention.kotlin-multiplatform")
}

kotlin {
    js {
        browser {
            commonWebpackConfig {
                outputFileName = "openrndr-program.js"
            }
        }
        binaries.executable()
    }

    sourceSets {
        getByName("jsMain") {
            // the programs of the WebGL demo, to draw them with WebGPU as they are. Their entry point stays there.
            kotlin.srcDir(rootProject.file("openrndr-js/openrndr-webgl-js-demo/src/jsMain/kotlin"))
            kotlin.exclude { it.file.path.contains("openrndr-webgl-js-demo") && it.name == "Main.kt" }
            // the images and fonts of the repository are served with the demos
            resources.srcDir(rootProject.file("data/images"))
            resources.srcDir(rootProject.file("data/fonts"))
            dependencies {
                implementation(project(":openrndr-application"))
                implementation(project(":openrndr-draw"))
                implementation(project(":openrndr-filter"))
                implementation(project(":openrndr-webgpu"))
                // to compare with, see the bench program
                implementation(project(":openrndr-js:openrndr-webgl"))
                implementation(libs.kotlin.coroutines)
                implementation(libs.kotlin.logging)
            }
        }
    }
}

tasks.named<ProcessResources>("jsProcessResources") {
    // the large Korean font and the 16-bit images are not used by the demos
    exclude("NotoSansKR*", "*16*.png", "grayscale*")
}
