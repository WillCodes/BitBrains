import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.models.ProductRelease
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.willcodes.bitbrains.build.CheckArchitectureTask
import org.willcodes.bitbrains.build.GenerateInternalApiListTask

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jetbrains.changelog")
    id("org.jetbrains.intellij.platform")
}

// The IDE the plugin compiles against and the oldest it supports.
val targetIde = "2026.3"

// Read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin.html
dependencies {
    testImplementation(libs.junit)

    // IntelliJ Platform Gradle Plugin Dependencies Extension - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html
    intellijPlatform {
        // Compile against the oldest supported IDE so newer-only APIs can't sneak in.
        intellijIdea(targetIde)
        testFramework(TestFrameworkType.Platform)

        // Version control is a separate bundled plugin; Git is another.
        bundledPlugin("com.intellij.platform.vcs")
        bundledPlugin("Git4Idea")

        // Review framework: product modules outside the core class path, so they are declared explicitly.
        bundledModule("intellij.platform.collaborationTools")
        bundledModule("intellij.platform.collaborationTools.shared")
        bundledModule("intellij.platform.collaborationTools.auth")
        bundledModule("intellij.platform.collaborationTools.auth.base")

        // Version-control product modules the review framework's change lists are built on (file paths, revisions,
        // the changes tree); public, outside the core class path.
        bundledModule("intellij.platform.vcs.core")
        bundledModule("intellij.platform.vcs.shared")
        bundledModule("intellij.platform.vcs.impl.shared")

        // Optional at runtime (<depends optional="true"> in plugin.xml); needed here only to compile compat.mcp.
        // The Air plugin needs no entry: it is reached by action id only.
        bundledPlugin("com.intellij.mcpServer")

        pluginVerifier()
    }
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            // Compatible with 2026.3 (branch 263) and every later version: no upper bound.
            sinceBuild = "263"
            untilBuild = provider { null }
        }
    }

    // `./gradlew verifyPlugin` checks the minimum supported IDE only.
    // `./gradlew buildPlugin verifyPlugin -PverifyAll` also checks the latest stable release and the latest EAP.
    // Downloaded IDEs are cached by Gradle, so repeated runs only download new releases.
    pluginVerification {
        ides {
            create(IntelliJPlatformType.IntellijIdea, targetIde)
            if (providers.gradleProperty("verifyAll").isPresent) {
                latest {
                    types = listOf(IntelliJPlatformType.IntellijIdea)
                    channels = listOf(ProductRelease.Channel.RELEASE)
                    sinceBuild = "263"
                }
                latest {
                    types = listOf(IntelliJPlatformType.IntellijIdea)
                    channels = listOf(ProductRelease.Channel.EAP)
                    sinceBuild = "263"
                }
            }
        }
    }
}

val internalApiListFile = layout.projectDirectory.file("config/architecture/review-framework-internal-api.txt")

// Regenerate after changing the target IDE version: ./gradlew generateInternalApiList, then commit the list.
val generateInternalApiList = tasks.register<GenerateInternalApiListTask>("generateInternalApiList") {
    val libDirectory = provider { intellijPlatform.platformPath.resolve("lib").toFile() }
    jars.from(libDirectory.map { lib -> fileTree(lib) { include("intellij.platform.collaborationTools*.jar") } })
    ideDescription = provider { intellijPlatform.platformPath.fileName.toString() }
    output = internalApiListFile
}

val checkArchitecture = tasks.register<CheckArchitectureTask>("checkArchitecture") {
    sources.from(fileTree("src/main"))
    targetIdeVersion = targetIde
    projectDirectory = layout.projectDirectory
    internalApiList = internalApiListFile
    // When both run, check against the freshly generated list.
    mustRunAfter(generateInternalApiList)
    report = layout.buildDirectory.file("reports/architecture/violations.txt")
}

tasks.check {
    dependsOn(checkArchitecture)
}

// Tests against a live Bitbucket sandbox run only on request: ./gradlew test -PliveTests --tests "*.live.*"
// They read BITBRAINS_TEST_TOKEN and BITBRAINS_TEST_REPO from the environment and skip when those are absent.
// The tests also require the system property set here, so no other runner starts them by accident.
val liveTests = providers.gradleProperty("liveTests").map { it != "false" }.getOrElse(false)
tasks.test {
    if (liveTests) {
        outputs.upToDateWhen { false }
        systemProperty("bitbrains.liveTests", "true")
    } else {
        exclude("org/willcodes/bitbrains/core/api/live/**")
    }
}

// The tests use the plugin's internal declarations. Kotlin's view of the main classes as a library leaves internal
// declarations out, so a change to one (a parameter with a default, for example) could leave stale test classes,
// from the build cache or from an incremental compile. The test compile therefore depends on the full content of
// the main classes, which also keys its cache entry correctly, and recompiles every test when it runs.
tasks.named<KotlinCompile>("compileTestKotlin") {
    inputs.files(sourceSets.main.map { it.output.classesDirs })
        .withPropertyName("mainClassesContent")
        .withNormalizer(ClasspathNormalizer::class.java)
    incremental = false
}

// The rule engine is plain Kotlin shared with the build logic, so its tests run with the plugin's tests.
// The tests are kept outside this repository; without them the engine is not added, so a bare checkout's
// test task has no sources instead of sources without tests.
if (layout.projectDirectory.dir("src/test/kotlin").asFile.isDirectory) {
    kotlin.sourceSets.named("test") {
        kotlin.srcDir("buildSrc/src/main/kotlin/org/willcodes/bitbrains/build/architecture")
    }
}
