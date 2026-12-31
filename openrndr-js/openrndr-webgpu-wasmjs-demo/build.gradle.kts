plugins {
    id("org.openrndr.convention.kotlin-multiplatform")
}

// the programs of openrndr-web-demo, ten applications on one page, to draw them with WebGPU as they are: their entry
// point gets another name, and their page too
val webDemoSources = tasks.register<Copy>("webDemoSources") {
    from(rootProject.file("openrndr-web-demo/src/webMain/kotlin"))
    into(layout.buildDirectory.dir("generated/webDemo/kotlin"))
    filter { it.replace("fun main()", "fun webDemo()") }
}
val webDemoResources = tasks.register<Copy>("webDemoResources") {
    from(rootProject.file("openrndr-web-demo/src/webMain/resources"))
    into(layout.buildDirectory.dir("generated/webDemo/resources"))
    rename("index.html", "page.html")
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
            kotlin.srcDir(webDemoSources)
            resources.srcDir(webDemoResources)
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
