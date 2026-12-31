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
            // an image of the repository is served with the demos
            resources.srcDir(rootProject.file("data/images"))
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
    // only the image the demos show
    exclude("*16*.png", "*.jpg")
}
