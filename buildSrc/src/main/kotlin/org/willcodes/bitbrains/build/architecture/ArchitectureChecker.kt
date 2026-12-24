package org.willcodes.bitbrains.build.architecture

/** One rule violation, with where it is, which rule, what is wrong and what to do about it. */
data class Violation(val path: String, val line: Int, val rule: String, val message: String, val fix: String) {
    fun format(): String = "$path:$line: [$rule] $message\n    fix: $fix"
}

enum class Layer { CORE, COMPAT, UI, AGENT }

/** A component of the plugin: a package under the root package, such as `core.api`, `ui.list` or `git`. */
data class Component(val name: String, val layer: Layer) {
    companion object {
        const val ROOT_PACKAGE = "org.willcodes.bitbrains"

        /** The component a package belongs to, or null when the package is outside the plugin or outside every layer. */
        fun of(packageName: String): Component? {
            if (!packageName.startsWith("$ROOT_PACKAGE.")) return null
            val parts = packageName.removePrefix("$ROOT_PACKAGE.").split('.')
            val layer = when (parts[0]) {
                "core" -> Layer.CORE
                "compat" -> Layer.COMPAT
                "ui" -> Layer.UI
                "agent" -> Layer.AGENT
                "git" -> return Component("git", Layer.UI)
                else -> return null
            }
            val second = parts.getOrNull(1) ?: return null
            return Component("${parts[0]}.$second", layer)
        }
    }
}

/**
 * Checks production sources against the plugin's placement rules:
 *
 * - `layers`: CORE uses CORE; a COMPAT component uses CORE and its own package only (not another COMPAT
 *   component); UI uses UI, COMPAT and CORE; AGENT uses AGENT, COMPAT and CORE. Every `core.*` package, such as
 *   `core.agent`, is a CORE component.
 * - `review-framework`: the review framework (`com.intellij.collaboration`) only in UI packages, `compat.collab` and `core.account`.
 * - `internal-api`: review-framework API marked internal only in `compat.collab`.
 * - `optional-plugins`: the MCP Server API and its SDK only in `compat.mcp`; Air types and action ids only in `compat.air`.
 * - `core-ui`: no Swing, AWT, platform UI classes (`com.intellij.ui`, `com.intellij.openapi.ui`) or `Dispatchers.EDT` in CORE.
 * - `rest-client`: `core.api` used only by `core.data` and `core.sync`; HTTP clients (including `URL.openConnection` and
 *   `URL.openStream`) only in `core.api`, `core.jira` and `core.media` (which fetches public images, such as
 *   avatars, from hosts its callers name, without credentials).
 * - `model-purity`: `core.model` uses nothing else from the plugin.
 * - `wording`: no references to project planning material anywhere in production sources.
 *
 * Kotlin files are checked for all rules, descriptor XML for `optional-plugins` and `wording`, other text files for `wording` only. Java
 * sources are rejected outright, since only Kotlin is parsed. Binary files are skipped by the caller, and SVG
 * images are not checked, since their path data reads like identifiers.
 *
 * Limits of the text-based analysis:
 * - String contents, including `${...}` templates, are not parsed as code, so a qualified name inside a
 *   template is not checked by the import-based rules. `wording` still sees the whole text.
 * - Internal review-framework members are matched by name, not by type. A class member counts as used when
 *   its owner's simple name and `.member` appear on the same line; a top-level member when its package is
 *   star-imported and the name is not explicitly imported from elsewhere. [KNOWN_COLLISIONS] lists names
 *   too common to match as `.name` through a star import alone.
 * - Consequently a class member is missed when called on a variable declared on another line, through `this`
 *   or without a receiver inside a class implementing the owner, inside `with(owner) { }`, through an import
 *   alias, or when overridden (declarations are not uses); names the compiler mangles, such as
 *   `constructor-impl`, never match. The Plugin Verifier's internal-API report covers these cases.
 */
class ArchitectureChecker(private val internalApi: InternalApiList) {

    fun check(files: List<SourceFile>): List<Violation> =
        files.flatMap { file ->
            when {
                file.path.endsWith(".kt") -> checkKotlin(KotlinSource(file)) + checkPlanningReferences(file)
                file.path.endsWith(".svg") -> emptyList()
                file.path.endsWith(".java") -> listOf(
                    Violation(file.path, 1, "layers", "Java source in production code; the placement rules check Kotlin only.", "Write the class in Kotlin."),
                )
                file.path.endsWith(".xml") -> checkDescriptor(file) + checkPlanningReferences(file)
                else -> checkPlanningReferences(file)
            }
        }.sortedWith(compareBy({ it.path }, { it.line }, { it.rule }))

    private fun checkKotlin(source: KotlinSource): List<Violation> {
        val path = source.file.path
        val pkg = source.packageName
            ?: return listOf(Violation(path, 1, "layers", "File has no package declaration.", "Declare a package under ${Component.ROOT_PACKAGE}.<layer>.<component>."))
        val component = Component.of(pkg)
            ?: return listOf(
                Violation(
                    path, 1, "layers", "Package '$pkg' is not inside a known layer.",
                    "Move the file into ${Component.ROOT_PACKAGE}.core.*, .compat.*, .ui.*, .agent.* or .git.",
                ),
            )
        val references = source.references()
        return buildList {
            references.forEach { (name, line) ->
                checkLayer(path, line, component, name)?.let(::add)
                checkFramework(path, line, component, name)?.let(::add)
                checkOptionalPlugins(path, line, component, name)?.let(::add)
                checkUiInCore(path, line, component, name)?.let(::add)
                checkApiAccess(path, line, component, name)?.let(::add)
            }
            if (component.name != COLLAB) addAll(checkInternalApi(source))
            if (component.layer == Layer.CORE) {
                findPattern(source, EDT_DISPATCHER).forEach {
                    add(Violation(path, it, "core-ui", "Dispatchers.EDT used in CORE package ${component.name}.", "Keep the UI thread out of CORE; switch to it in the UI package that needs it."))
                }
            }
            if (component.name !in HTTP_OWNERS) {
                findPattern(source, URL_CONNECTION).forEach {
                    add(Violation(path, it, "rest-client", "Opens a URL connection in ${component.name}.", "Only core.api talks to Bitbucket and only core.jira to Jira."))
                }
            }
            if (component.name != AIR) {
                source.strings.filter { AIR_ACTION.containsMatchIn(it.value) }.forEach {
                    add(Violation(path, it.line, "optional-plugins", "Air action id used outside compat.air.", "Reach Air only through compat.air."))
                }
            }
        }.distinct()
    }

    private fun checkLayer(path: String, line: Int, from: Component, name: String): Violation? {
        if (!name.startsWith("${Component.ROOT_PACKAGE}.")) return null
        val to = Component.of(name) ?: return null
        if (to.name == from.name) return null
        if (from.name == MODEL) {
            return Violation(path, line, "model-purity", "core.model uses ${to.name} ($name).", "Keep core.model free of other plugin packages; move the type into core.model or the dependency out of it.")
        }
        val allowed = when (from.layer) {
            Layer.CORE -> to.layer == Layer.CORE
            Layer.COMPAT -> to.layer == Layer.CORE
            Layer.UI -> to.layer == Layer.UI || to.layer == Layer.COMPAT || to.layer == Layer.CORE
            Layer.AGENT -> to.layer == Layer.AGENT || to.layer == Layer.COMPAT || to.layer == Layer.CORE
        }
        return if (allowed) null else Violation(
            path, line, "layers", "${from.layer} package ${from.name} uses ${to.layer} package ${to.name} ($name).",
            "Depend downwards only (AGENT/UI -> COMPAT -> CORE; UI and AGENT never on each other); invert the dependency with an interface in the lower layer.",
        )
    }

    private fun checkFramework(path: String, line: Int, from: Component, name: String): Violation? {
        if (!name.startsWith("com.intellij.collaboration.")) return null
        if (from.layer == Layer.UI || from.name == COLLAB || from.name == ACCOUNT) return null
        return Violation(path, line, "review-framework", "Review framework class $name used in ${from.name}.", "Use the review framework only in UI packages, compat.collab or core.account.")
    }

    private fun checkOptionalPlugins(path: String, line: Int, from: Component, name: String): Violation? {
        if (MCP_PREFIXES.any { name.startsWith(it) } && from.name != MCP) {
            return Violation(path, line, "optional-plugins", "MCP Server API $name used in ${from.name}.", "Use the MCP Server API and its SDK only in compat.mcp.")
        }
        if (AIR_PREFIXES.any { name.startsWith(it) } && from.name != AIR) {
            return Violation(path, line, "optional-plugins", "Air type $name used in ${from.name}.", "Reach Air only through compat.air.")
        }
        return null
    }

    private fun checkUiInCore(path: String, line: Int, from: Component, name: String): Violation? {
        if (from.layer != Layer.CORE) return null
        if (UI_PREFIXES.none { name.startsWith(it) } && name != EDT_IMPORT) return null
        return Violation(path, line, "core-ui", "UI class $name used in CORE package ${from.name}.", "Keep Swing, AWT and com.intellij.ui out of CORE; move the code to a UI package.")
    }

    private fun checkApiAccess(path: String, line: Int, from: Component, name: String): Violation? {
        if (name.startsWith("${Component.ROOT_PACKAGE}.core.api.") || name == "${Component.ROOT_PACKAGE}.core.api") {
            if (from.name !in API_USERS) {
                return Violation(path, line, "rest-client", "core.api used in ${from.name} ($name).", "Go through core.data (or core.sync for polling); only they call the REST client.")
            }
        }
        if (HTTP_PREFIXES.any { name.startsWith(it) } && from.name !in HTTP_OWNERS) {
            return Violation(path, line, "rest-client", "HTTP client $name used in ${from.name}.", "Only core.api talks to Bitbucket and only core.jira to Jira.")
        }
        return null
    }

    private fun checkInternalApi(source: KotlinSource): List<Violation> {
        val path = source.file.path
        val fix = "Wrap the internal API in compat.collab and use the wrapper."
        val out = mutableListOf<Violation>()
        fun isInternalClass(name: String): Boolean =
            internalApi.classes.contains(name) ||
                internalApi.classes.any { name.startsWith("$it.") } ||
                internalApi.packages.contains(name.substringBeforeLast('.'))

        source.imports.forEach { import ->
            when {
                import.isStar && import.name in internalApi.packages ->
                    out += Violation(path, import.line, "internal-api", "Imports the internal package ${import.name}.", fix)
                !import.isStar && isInternalClass(import.name) ->
                    out += Violation(path, import.line, "internal-api", "Imports internal class ${import.name}.", fix)
                !import.isStar && internalApi.members.any { it.isTopLevel && "${it.ownerPackage}.${it.name}" == import.name } ->
                    out += Violation(path, import.line, "internal-api", "Imports internal function ${import.name}.", fix)
            }
        }
        val qualified = source.qualifiedReferences()
        val topLevelNames = internalApi.members.filter { it.isTopLevel }.map { "${it.ownerPackage}.${it.name}" }.toSet()
        qualified.forEach { (name, line) ->
            if (!name.startsWith("com.intellij.collaboration.")) return@forEach
            if (isInternalClass(name)) out += Violation(path, line, "internal-api", "Uses internal class $name.", fix)
            else if (name in topLevelNames) out += Violation(path, line, "internal-api", "Calls internal function $name.", fix)
        }

        val explicitImports = source.imports.filter { !it.isStar }.map { it.name }.toSet()
        val starPackages = source.imports.filter { it.isStar }.map { it.name }.toSet()
        // Internal classes reached through a star import, by simple name.
        internalApi.classes.filter { it.substringBeforeLast('.') in starPackages }.forEach { cls ->
            val simple = cls.substringAfterLast('.')
            findWord(source, simple).forEach { line -> out += Violation(path, line, "internal-api", "Uses internal class $cls through a star import.", fix) }
        }
        // Internal members, matched by name where their owner is in scope; see the class comment for the limits.
        internalApi.members.forEach { member ->
            val ownerInScope = when {
                member.isTopLevel -> member.ownerPackage in starPackages
                else -> member.callableOwner in explicitImports || member.callableOwner.substringBeforeLast('.') in starPackages ||
                    qualified.any { it.first.startsWith(member.callableOwner) }
            }
            if (!ownerInScope) return@forEach
            val ownerSimple = member.callableOwner.substringAfterLast('.')
            member.sourceNames.forEach { name ->
                val lines = when {
                    member.isTopLevel -> {
                        val importedElsewhere = source.imports.any {
                            !it.isStar && it.name.substringAfterLast('.') == name && it.name.substringBeforeLast('.') != member.ownerPackage
                        }
                        if (importedElsewhere) emptyList() else findCall(source, name, dotted = name !in KNOWN_COLLISIONS)
                    }
                    name == ownerSimple -> findCall(source, name, dotted = false)
                    else -> findMemberCall(source, ownerSimple, name)
                }
                lines.forEach { line ->
                    out += Violation(path, line, "internal-api", "Calls internal member ${member.owner}#${member.name}.", fix)
                }
            }
        }
        return out
    }

    private fun findWord(source: KotlinSource, word: String): List<Int> {
        val regex = Regex("""\b${Regex.escape(word)}\b""")
        return source.codeLines.mapIndexedNotNull { index, line ->
            val trimmed = line.trim()
            if (!trimmed.startsWith("import ") && regex.containsMatchIn(line)) index + 1 else null
        }
    }

    private fun findPattern(source: KotlinSource, pattern: Regex): List<Int> =
        source.codeLines.mapIndexedNotNull { index, line ->
            if (!line.trim().startsWith("import ") && pattern.containsMatchIn(line)) index + 1 else null
        }

    /** Lines calling [name] without a receiver, or (when [dotted]) as `.name` on any receiver. */
    private fun findCall(source: KotlinSource, name: String, dotted: Boolean = true): List<Int> {
        val escaped = Regex.escape(name)
        val bare = """(?<![\w.])$escaped\s*[({]"""
        val call = Regex(if (dotted) """(?:\.\s*$escaped\b|$bare)""" else bare)
        return codeLinesWithoutDeclarations(source, escaped).mapNotNull { (line, text) -> if (call.containsMatchIn(text)) line else null }
    }

    /** Lines naming [owner] and accessing `.name`: `Owner.name`, or a receiver typed or cast as the owner on the same line. */
    private fun findMemberCall(source: KotlinSource, owner: String, name: String): List<Int> {
        val escaped = Regex.escape(name)
        val ownerWord = Regex("""\b${Regex.escape(owner)}\b""")
        val access = Regex("""\.\s*$escaped\b""")
        return codeLinesWithoutDeclarations(source, escaped).mapNotNull { (line, text) ->
            if (ownerWord.containsMatchIn(text) && access.containsMatchIn(text)) line else null
        }
    }

    /** Non-import code lines with same-named function declarations blanked, since a declaration is not a use. */
    private fun codeLinesWithoutDeclarations(source: KotlinSource, escapedName: String): List<Pair<Int, String>> {
        val declaration = Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:[\w.]+\.)?$escapedName\b""")
        return source.codeLines.mapIndexedNotNull { index, line ->
            if (line.trim().startsWith("import ")) null else index + 1 to declaration.replace(line, " ")
        }
    }

    private fun checkDescriptor(file: SourceFile): List<Violation> {
        val name = file.path.substringAfterLast('/')
        return file.text.lines().flatMapIndexed { index, line ->
            buildList {
                if (name != MCP_DESCRIPTOR && (line.contains("mcpServer.") || line.contains("com.intellij.mcpserver"))) {
                    add(Violation(file.path, index + 1, "optional-plugins", "MCP Server extension outside $MCP_DESCRIPTOR.", "Register MCP Server extensions only in $MCP_DESCRIPTOR."))
                }
                if (name != AIR_DESCRIPTOR && AIR_ACTION.containsMatchIn(line)) {
                    add(Violation(file.path, index + 1, "optional-plugins", "Air action id outside $AIR_DESCRIPTOR.", "Refer to Air actions only from compat.air and $AIR_DESCRIPTOR."))
                }
            }
        }
    }

    private fun checkPlanningReferences(file: SourceFile): List<Violation> =
        file.text.lines().flatMapIndexed { index, line ->
            PLANNING_PATTERNS.mapNotNull { (pattern, what) ->
                pattern.find(line)?.let {
                    Violation(
                        file.path, index + 1, "wording", "Refers to $what ('${it.value}').",
                        "Describe what the plugin does instead; planning references belong in planning documents only.",
                    )
                }
            }
        }

    companion object {
        private const val MODEL = "core.model"
        private const val ACCOUNT = "core.account"
        private const val COLLAB = "compat.collab"
        private const val MCP = "compat.mcp"
        private const val AIR = "compat.air"
        private const val MCP_DESCRIPTOR = "bitbrains-with-mcp.xml"
        private const val AIR_DESCRIPTOR = "bitbrains-with-air.xml"

        private val API_USERS = setOf("core.api", "core.data", "core.sync")
        /** Bitbucket's REST client, the Jira client, and the public image fetcher (caller-chosen image hosts, no credentials). */
        private val HTTP_OWNERS = setOf("core.api", "core.jira", "core.media")
        private val MCP_PREFIXES = listOf("com.intellij.mcpserver.", "io.modelcontextprotocol.")
        private val AIR_PREFIXES = listOf("com.intellij.air.", "com.intellij.aiagentextensions.")
        private val UI_PREFIXES = listOf("javax.swing.", "java.awt.", "com.intellij.ui.", "com.intellij.openapi.ui.")
        private const val EDT_IMPORT = "com.intellij.openapi.application.EDT"
        private val EDT_DISPATCHER = Regex("""\bDispatchers\s*\.\s*EDT\b""")
        private val HTTP_PREFIXES = listOf(
            "java.net.http.", "java.net.HttpURLConnection", "java.net.URLConnection", "javax.net.ssl.HttpsURLConnection",
            "com.intellij.util.io.HttpRequests",
        )
        private val URL_CONNECTION = Regex("""\.\s*(?:openConnection|openStream)\s*\(""")

        /** Internal top-level member names too common to flag as `.name` through a star import alone. */
        val KNOWN_COLLISIONS = setOf("items", "gap")
        private val AIR_ACTION = Regex("""\bAgentPrompt\.\w+""")

        /** Prefixes of the identifiers used in the requirements, each followed by `-<digits>`. */
        val REQUIREMENT_PREFIXES = listOf(
            "AUTH", "LIST", "DET", "TL", "DIFF", "ED", "ACT", "DRAFT", "NEW", "GIT", "TASK", "PIPE", "SUG", "MEN",
            "NOTIF", "JIRA", "AGT", "LINK", "HAND", "TRI", "Q", "M", "O", "UI",
        )

        /** Planning document names that are only recognised with their `.md` extension, being ordinary words otherwise. */
        val PLANNING_DOCUMENTS = listOf(
            "REQUIREMENTS", "ARCHITECTURE", "DECISIONS", "STATUS", "QUESTIONS", "COMPONENTS", "TRACE",
        )

        /** Planning document names recognised with or without an extension. */
        val DISTINCT_PLANNING_DOCUMENTS = listOf("IMPLEMENTATION_PLAN", "ORCHESTRATION", "STAGE0-SUMMARY", "STAGE0_SUMMARY")

        val PLANNING_PATTERNS: List<Pair<Regex, String>> = listOf(
            Regex("""\b(?:${REQUIREMENT_PREFIXES.joinToString("|")})-\d+[a-z]?\b""") to "a requirement id",
            Regex("""\bA[1-7]\b""") to "an architecture decision id",
            Regex("""\bR[1-8]\b""") to "an architecture rule id",
            Regex("""\bWP-?\d+\b|\bwork[ -]packages?\b""", RegexOption.IGNORE_CASE) to "a work package",
            Regex("""\bCP-?\d{1,2}\b|\b[Cc]heckpoint\s+\d+\b""") to "a checkpoint",
            Regex("""\bS[0-9]\b""") to "a spike",
            Regex("""\bspikes?\b""", RegexOption.IGNORE_CASE) to "a spike",
            Regex("""\bD-\d{3}\b|\bF-\d{2}\b""") to "a decision or feedback number",
            Regex("""\b(?:${PLANNING_DOCUMENTS.joinToString("|")})\.md\b""", RegexOption.IGNORE_CASE) to "a planning document",
            Regex("""\b(?:${DISTINCT_PLANNING_DOCUMENTS.joinToString("|")})\b""", RegexOption.IGNORE_CASE) to "a planning document",
            Regex("""\bimplementation plan\b""", RegexOption.IGNORE_CASE) to "a planning document",
        )
    }
}
