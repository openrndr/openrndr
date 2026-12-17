@file:Suppress("INACCESSIBLE_TYPE")


plugins {
    id("org.openrndr.convention.kotlin-jvm")
}


dependencies {
    implementation(project(":openrndr-application"))
    runtimeOnly(project(":openrndr-jvm:openrndr-application-sdl"))
    implementation(project(":openrndr-draw"))
    implementation(project(":openrndr-filter"))
    implementation(project(":openrndr-extensions"))
    implementation(project(":openrndr-jvm:openrndr-dialogs"))
    implementation(project(":openrndr-jvm:openrndr-vulkan"))
    implementation(project(":openrndr-jvm:openrndr-openal"))
    implementation(project(":openrndr-jvm:openrndr-ffmpeg"))
    implementation(libs.kotlin.coroutines)
    implementation(libs.kotlin.reflect)
    runtimeOnly(libs.slf4j.simple)
}

// the demos run with the SDL application, which draws with the Vulkan backend when it is on the class path. The
// tasks an IDE makes to run a main function:
tasks.withType<JavaExec>().configureEach {
    if (System.getProperty("os.name").lowercase().contains("mac")) {
        jvmArgs("-XstartOnFirstThread")
    }
}
