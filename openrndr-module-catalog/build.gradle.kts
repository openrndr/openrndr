plugins {
    `version-catalog`
    `maven-publish`
    id("com.gradleup.nmcp")
    signing
}

repositories {
    mavenCentral()
}

catalog {
    versionCatalog {
        library("animatable", "org.openrndr:openrndr-animatable:$version")
        library("application-core", "org.openrndr:openrndr-application:$version")
        library("application-glfw", "org.openrndr:openrndr-application-glfw:$version")
        library("application-awt", "org.openrndr:openrndr-application-awt:$version")
        library("application-egl", "org.openrndr:openrndr-application-egl:$version")
        library("application-sdl", "org.openrndr:openrndr-application-sdl:$version")
        library("bidi-text-driver", "org.openrndr:openrndr-bidi-text-driver:$version")
        library("binpack", "org.openrndr:openrndr-binpack:$version")
        library("color", "org.openrndr:openrndr-color:$version")
        library("dialogs", "org.openrndr:openrndr-dialogs:$version")
        library("draw", "org.openrndr:openrndr-draw:$version")
        library("event", "org.openrndr:openrndr-event:$version")
        // we can't name this 'extensions' because it is a keyword in Gradle
        library("orextensions", "org.openrndr:openrndr-extensions:$version")
        library("ffmpeg", "org.openrndr:openrndr-ffmpeg:$version")
        library("filter", "org.openrndr:openrndr-filter:$version")
        library("fontdriver-freetype", "org.openrndr:openrndr-fontdriver-freetype:$version")
        library("gl3", "org.openrndr:openrndr-gl3:$version")
        library("gl-common", "org.openrndr:openrndr-gl-common:$version")
        library("kartifex", "org.openrndr:openrndr-kartifex:$version")
        library("ktessellation", "org.openrndr:openrndr-ktessellation:$version")
        library("math", "org.openrndr:openrndr-math:$version")
        library("openal", "org.openrndr:openrndr-openal:$version")
        library("shape", "org.openrndr:openrndr-shape:$version")
        library("textshapingdriver-harfbuzz", "org.openrndr:openrndr-textshapingdriver-harfbuzz:$version")
        library("utils", "org.openrndr:openrndr-utils:$version")
        library("vulkan", "org.openrndr:openrndr-vulkan:$version")
        library("webgpu", "org.openrndr:openrndr-webgpu:$version")

        bundle("basic", listOf("application-core", "draw", "utils"))
        bundle("video", listOf("ffmpeg", "openal"))
        bundle("runtime-glfw", listOf("application-glfw"))
        bundle("runtime-sdl", listOf("application-sdl"))
    }
}

group = "org.openrndr"

publishing {
    publications {
        create<MavenPublication>("maven") {
            groupId = "org.openrndr"
            artifactId = project.name
            description = project.name
            from(components["versionCatalog"])
            pom {
                name.set(project.name)
                description.set(project.name)
                url.set("https://openrndr.org")
                developers {
                    developer {
                        id.set("edwinjakobs")
                        name.set("Edwin Jakobs")
                        email.set("edwin@openrndr.org")
                    }
                }

                licenses {
                    license {
                        name.set("BSD-2-Clause")
                        url.set("https://github.com/openrndr/openrndr/blob/master/LICENSE")
                        distribution.set("repo")
                    }
                }

                scm {
                    connection.set("scm:git:git@github.com:openrndr/openrndr.git")
                    developerConnection.set("scm:git:ssh://github.com/openrndr/openrndr.git")
                    url.set("https://github.com/openrndr/openrndr")
                }
            }
        }
    }
}

signing {
    val isReleaseVersion = !(version.toString()).endsWith("SNAPSHOT")
    setRequired({ isReleaseVersion && gradle.taskGraph.hasTask("publish") })
    sign(publishing.publications)
}
