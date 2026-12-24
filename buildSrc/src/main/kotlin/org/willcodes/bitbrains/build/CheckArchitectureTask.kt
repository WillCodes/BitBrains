package org.willcodes.bitbrains.build

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.willcodes.bitbrains.build.architecture.ArchitectureChecker
import org.willcodes.bitbrains.build.architecture.InternalApiList
import org.willcodes.bitbrains.build.architecture.SourceFile

/**
 * Fails the build when production sources break the plugin's placement rules (see [ArchitectureChecker]).
 * Writes a report even when clean, so the task is cacheable and up to date when nothing changed.
 */
@CacheableTask
abstract class CheckArchitectureTask : DefaultTask() {

    /** Every production source and resource; binary files are skipped. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    /** Project directory, used only to print paths relative to it. */
    @get:Internal
    abstract val projectDirectory: DirectoryProperty

    /** The checked-in list of review-framework API marked internal. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val internalApiList: RegularFileProperty

    /** The IDE version the build compiles against; the internal API list must have been generated from it. */
    @get:Input
    abstract val targetIdeVersion: Property<String>

    @get:OutputFile
    abstract val report: RegularFileProperty

    init {
        group = "verification"
        description = "Checks layer, platform-API placement and wording rules on production sources."
    }

    @TaskAction
    fun check() {
        val root = projectDirectory.get().asFile
        val files = sources.files.filter { it.isFile && it.extension.lowercase() !in BINARY_EXTENSIONS }.sortedBy { it.path }.map { file ->
            SourceFile(file.relativeTo(root).invariantSeparatorsPath, file.readText())
        }
        val listLines = internalApiList.get().asFile.readLines()
        InternalApiList.versionMismatch(listLines, targetIdeVersion.get())?.let {
            throw GradleException("$it Run ./gradlew generateInternalApiList and commit the result.")
        }
        val list = InternalApiList.parse(listLines)
        val violations = ArchitectureChecker(list).check(files)
        val text = if (violations.isEmpty()) "No violations in ${files.size} files.\n"
        else violations.joinToString("\n", postfix = "\n") { it.format() }
        report.get().asFile.apply { parentFile.mkdirs() }.writeText(text)
        if (violations.isNotEmpty()) {
            throw GradleException("Architecture check found ${violations.size} violation(s):\n$text")
        }
        logger.info("Architecture check: ${files.size} files, no violations.")
    }

    private companion object {
        val BINARY_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "ico", "icns", "bmp", "webp", "jar", "class", "zip", "ttf", "otf", "woff", "woff2")
    }
}
