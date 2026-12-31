rootProject.name = "openrndr"
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.7.0"
}
includeBuild("build-logic")
include(
    listOf(
        "openrndr-application",
        "openrndr-common-demo",
        "openrndr-core",
        "openrndr-demos",
        "openrndr-draw",
        "openrndr-gl-common",
        "openrndr-math",
        "openrndr-color",
        "openrndr-shape",
        "openrndr-event",
        "openrndr-binpack",
        "openrndr-bidi-text-driver",
        "openrndr-filter",
        "openrndr-platform",

        "openrndr-animatable",
        "openrndr-jvm:openrndr-dialogs",

        "openrndr-jvm:openrndr-application-awt",
        "openrndr-jvm:openrndr-application-egl",
        "openrndr-jvm:openrndr-application-glfw",
        "openrndr-jvm:openrndr-application-sdl",
        "openrndr-jvm:openrndr-gl3",
        "openrndr-jvm:openrndr-gl3-support",
        "openrndr-jvm:openrndr-vulkan",
        "openrndr-jvm:openrndr-openal",


        "openrndr-jvm:openrndr-ffmpeg",
        "openrndr-jvm:openrndr-fontdriver-stb",
        "openrndr-jvm:openrndr-imagedriver-stb",

        "openrndr-jvm:openrndr-fontdriver-freetype",
        "openrndr-jvm:openrndr-textshapingdriver-harfbuzz",

        "openrndr-js:openrndr-webgl",
        "openrndr-js:openrndr-webgl-js-demo",
        "openrndr-js:openrndr-webgl-wasmjs-demo",
        "openrndr-js:openrndr-webgpu-js-demo",
        "openrndr-js:openrndr-webgpu-wasmjs-demo",
        "openrndr-js:openrndr-image-driver-browser",
        "openrndr-js:openrndr-fontdriver-harfbuzzjs",
        "openrndr-js:openrndr-textshapingdriver-harfbuzzjs",
        "openrndr-extensions",
        "openrndr-nullgl",
        "openrndr-webgpu",
        "openrndr-utils",
        "openrndr-webfont",
        "openrndr-dds",
        "openrndr-kartifex",
        "openrndr-ktessellation",

        "openrndr-dependency-catalog",
        "openrndr-module-catalog",

        "openrndr-web-demo"
    )
)