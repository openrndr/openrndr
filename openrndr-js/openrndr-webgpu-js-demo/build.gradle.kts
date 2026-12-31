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
// the programs of openrndr-common-demo, each with an entry point of the name of its file
val commonDemoSources = tasks.register<Copy>("commonDemoSources") {
    from(rootProject.file("openrndr-common-demo/src/commonDemo/kotlin"))
    into(layout.buildDirectory.dir("generated/commonDemo/kotlin"))
    eachFile {
        val name = file.nameWithoutExtension
        filter { it.replace("fun main()", "fun entry_$name()") }
    }
}
val webDemoResources = tasks.register<Copy>("webDemoResources") {
    from(rootProject.file("openrndr-web-demo/src/webMain/resources"))
    into(layout.buildDirectory.dir("generated/webDemo/resources"))
    rename("index.html", "page.html")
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
            kotlin.srcDir(webDemoSources)
            kotlin.srcDir(commonDemoSources)
            resources.srcDir(webDemoResources)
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
