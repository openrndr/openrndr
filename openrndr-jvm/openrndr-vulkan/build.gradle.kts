plugins {
    id("org.openrndr.convention.kotlin-jvm")
    id("org.openrndr.convention.variant")
}

variants {
    // LWJGL ships MoltenVK as the Vulkan natives for macOS, elsewhere the system's Vulkan loader is used
    val nativeLibs = listOf(libs.lwjgl.core, libs.lwjgl.shaderc, libs.lwjgl.spvc, libs.lwjgl.vma)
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
    testImplementation(project(":openrndr-shape"))
    testImplementation(project(":openrndr-math"))
    testImplementation(project(":openrndr-filter"))
    testImplementation(project(":openrndr-jvm:openrndr-fontdriver-freetype"))
    testImplementation(project(":openrndr-jvm:openrndr-textshapingdriver-harfbuzz"))
    implementation(libs.kotlin.coroutines)
    implementation(libs.lwjgl.core)
    implementation(libs.lwjgl.vulkan)
    implementation(libs.lwjgl.shaderc)
    implementation(libs.lwjgl.spvc)
    implementation(libs.lwjgl.vma)
}
