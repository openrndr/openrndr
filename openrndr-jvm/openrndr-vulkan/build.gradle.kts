plugins {
    id("org.openrndr.convention.kotlin-jvm")
    id("org.openrndr.convention.publish-jvm")
    id("org.openrndr.convention.variant")
}

variants {
    // LWJGL ships MoltenVK as the Vulkan natives for macOS, elsewhere the system's Vulkan loader is used
    val nativeLibs = listOf(libs.lwjgl.core, libs.lwjgl.shaderc, libs.lwjgl.spvc, libs.lwjgl.vma, libs.lwjgl.sdl)
    val macosNativeLibs = nativeLibs + libs.lwjgl.vulkan

    platform(OperatingSystemFamily.MACOS, MachineArchitecture.ARM64) {
        dependencies {
            macosNativeLibs.forEach {
                runtimeOnly(it.get().withClassifier("natives-macos-arm64"))
            }
        }
    }
    platform(OperatingSystemFamily.MACOS, MachineArchitecture.X86_64) {
        dependencies {
            macosNativeLibs.forEach {
                runtimeOnly(it.get().withClassifier("natives-macos"))
            }
        }
    }
    platform(OperatingSystemFamily.LINUX, MachineArchitecture.ARM64) {
        dependencies {
            nativeLibs.forEach {
                runtimeOnly(it.get().withClassifier("natives-linux-arm64"))
            }
        }
    }
    platform(OperatingSystemFamily.LINUX, MachineArchitecture.X86_64) {
        dependencies {
            nativeLibs.forEach {
                runtimeOnly(it.get().withClassifier("natives-linux"))
            }
        }
    }
    platform(OperatingSystemFamily.WINDOWS, MachineArchitecture.ARM64) {
        dependencies {
            nativeLibs.forEach {
                runtimeOnly(it.get().withClassifier("natives-windows-arm64"))
            }
        }
    }
    platform(OperatingSystemFamily.WINDOWS, MachineArchitecture.X86_64) {
        dependencies {
            nativeLibs.forEach {
                runtimeOnly(it.get().withClassifier("natives-windows"))
            }
        }
    }
}

dependencies {
    implementation(project(":openrndr-application"))
    implementation(project(":openrndr-draw"))
    implementation(project(":openrndr-gl-common"))
    // the SDL application presents to windows with GraphicsSDLVulkan
    implementation(project(":openrndr-jvm:openrndr-application-sdl"))
    implementation(libs.lwjgl.sdl)
    testImplementation(project(":openrndr-shape"))
    testImplementation(project(":openrndr-math"))
    testImplementation(project(":openrndr-filter"))
    testImplementation(project(":openrndr-jvm:openrndr-fontdriver-freetype"))
    testImplementation(project(":openrndr-jvm:openrndr-textshapingdriver-harfbuzz"))
    testImplementation(project(":openrndr-jvm:openrndr-imagedriver-stb"))
    implementation(libs.kotlin.coroutines)
    implementation(libs.lwjgl.core)
    implementation(libs.lwjgl.vulkan)
    implementation(libs.lwjgl.shaderc)
    implementation(libs.lwjgl.spvc)
    implementation(libs.lwjgl.vma)
}

dependencies {
    demoImplementation(project(":openrndr-application"))
    demoImplementation(project(":openrndr-draw"))
    demoImplementation(project(":openrndr-math"))
    demoImplementation(project(":openrndr-jvm:openrndr-application-sdl"))
    demoRuntimeOnly(libs.slf4j.simple)
}

sourceSets {
    val main = getByName("main")
    getByName("demo") {
        runtimeClasspath += main.runtimeClasspath
        compileClasspath += main.compileClasspath
    }
}

// the demos run with the SDL application and the Vulkan backend: the tasks below and the ones an IDE makes to run a
// main function of src/demo
tasks.withType<JavaExec>().configureEach {
    systemProperty("org.openrndr.sdl.graphics", "vulkan")
    systemProperty("org.openrndr.application", "SDL")
    if (System.getProperty("os.name").lowercase().contains("mac")) {
        jvmArgs("-XstartOnFirstThread")
    }
}

tasks.register<JavaExec>("runDemoVulkanWindow01") {
    group = "demo"
    description = "Runs DemoVulkanWindow01, an SDL window drawn with the Vulkan backend"
    mainClass.set("DemoVulkanWindow01Kt")
    classpath = sourceSets.getByName("demo").runtimeClasspath
}

tasks.test {
    // the tests keep their SPIR-V and pipeline caches out of the user's caches
    systemProperty("org.openrndr.vulkan.cache", layout.buildDirectory.dir("vulkan-cache").get().asFile.absolutePath)
    // -Popenrndr.vulkan.library=<path> runs the tests with that Vulkan library, an installed MoltenVK for one,
    // instead of the one LWJGL ships
    providers.gradleProperty("openrndr.vulkan.library").orNull?.let {
        inputs.property("openrndr.vulkan.library", it)
        systemProperty("org.lwjgl.vulkan.libname", it)
    }
    // -Popenrndr.vulkan.validation=true runs the tests with the Khronos validation layer, which needs the Vulkan
    // loader as the library; the layer takes its settings, best practices for one, from the environment
    providers.gradleProperty("openrndr.vulkan.validation").orNull?.let {
        inputs.property("openrndr.vulkan.validation", it)
        systemProperty("org.openrndr.vulkan.validation", it)
        for (name in listOf("VK_ICD_FILENAMES", "VK_LAYER_PATH")) System.getenv(name)?.let { value -> environment(name, value) }
        System.getenv().filterKeys { key -> key.startsWith("VK_KHRONOS_VALIDATION_") }.forEach { (name, value) -> environment(name, value) }
    }
}
