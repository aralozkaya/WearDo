package org.aralozkaya.weardo.e2e.harness

import java.io.File
import java.util.jar.JarFile

/**
 * Pure-Kotlin repository, version-catalog, attribution-ledger, source-import,
 * and classpath-artifact inspection helpers for F1–F3 and F17 compliance tests.
 */
object RepoInspectionHelper {

    data class CatalogVersion(val alias: String, val version: String)

    data class CatalogLibrary(
        val alias: String,
        val group: String,
        val name: String,
        val versionRef: String?,
        val inlineVersion: String?,
    ) {
        fun resolvedVersion(versions: Map<String, String>): String? =
            inlineVersion ?: versionRef?.let { versions[it] }

        val coordinate: String get() = "$group:$name"
    }

    data class CatalogPlugin(
        val alias: String,
        val id: String,
        val versionRef: String?,
        val inlineVersion: String?,
    ) {
        fun resolvedVersion(versions: Map<String, String>): String? =
            inlineVersion ?: versionRef?.let { versions[it] }
    }

    data class VersionCatalog(
        val versions: Map<String, String>,
        val libraries: List<CatalogLibrary>,
        val plugins: List<CatalogPlugin>,
    )

    data class NoticeEntry(
        val library: String,
        val coordinateColumn: String,
        val license: String,
        val copyright: String,
        val sourceUrl: String,
        val modules: String,
    )

    data class CoordinateMatcher(
        val group: String,
        val namePrefix: String,
        val exactName: String?,
        val version: String?,
    ) {
        fun matches(
            group: String,
            name: String,
            version: String?,
            requireVersionMatch: Boolean = true,
            unresolvedVersionRef: Boolean = false,
        ): Boolean {
            if (this.group != group) return false
            val nameOk = if (exactName != null) {
                name == exactName
            } else {
                name.startsWith(namePrefix)
            }
            if (!nameOk) return false
            if (requireVersionMatch) {
                if (unresolvedVersionRef) return false
                if (version != null && this.version != version) {
                    return false
                }
            }
            return true
        }
    }

    data class PluginMatcher(
        val id: String,
        val version: String?,
    ) {
        fun matches(
            pluginId: String,
            version: String?,
            unresolvedVersionRef: Boolean = false,
        ): Boolean {
            if (this.id != pluginId) return false
            if (unresolvedVersionRef) return false
            if (version != null && this.version != version) return false
            return true
        }
    }

    data class SettingsModule(
        val gradlePath: String,
        val projectDir: File,
    )

    data class ParsedSettings(
        val rootProjectName: String?,
        val includedPaths: List<String>,
        val modules: Map<String, SettingsModule>,
    )

    val FORBIDDEN_COPYLEFT_ARTIFACT_REGEX = Regex(
        """(?:^|[^a-z0-9])(ical4android|dav4jvm|davx5-ose|cert4android|lib-recur|agpl(?:v?\d+)?|lgpl(?:v?\d+)?|gpl(?:v?\d+)?)(?:[^a-z0-9]|$)""",
        RegexOption.IGNORE_CASE,
    )

    val FORBIDDEN_COPYLEFT_CONTENT_PATTERNS = listOf(
        Regex("""GNU\s+GENERAL\s+PUBLIC\s+LICENSE""", RegexOption.IGNORE_CASE),
        Regex("""GNU\s+AFFERO\s+GENERAL\s+PUBLIC\s+LICENSE""", RegexOption.IGNORE_CASE),
        Regex("""GNU\s+LESSER\s+GENERAL\s+PUBLIC\s+LICENSE""", RegexOption.IGNORE_CASE),
        Regex("""GNU\s+LIBRARY\s+GENERAL\s+PUBLIC\s+LICENSE""", RegexOption.IGNORE_CASE),
        Regex("""SPDX-License-Identifier:\s*(?:A|L)?GPL""", RegexOption.IGNORE_CASE),
        Regex("""redistribute\s+it\s+and/or\s+modify\s+it\s+under\s+the\s+terms\s+of\s+the\s+GNU""", RegexOption.IGNORE_CASE),
    )

    private val COMPOSE_BOM_MANAGED_GROUPS = setOf(
        "androidx.compose.animation",
        "androidx.compose.foundation",
        "androidx.compose.material",
        "androidx.compose.material3",
        "androidx.compose.runtime",
        "androidx.compose.ui",
    )

    private val ANDROID_PLUGIN_IDS = setOf(
        "com.android.application",
        "com.android.library",
        "com.android.test",
        "com.android.dynamic-feature",
    )

    val ALLOWED_NOTICE_LICENSES = setOf(
        "Apache-2.0",
        "MIT",
        "BSD-2-Clause",
        "BSD-2-Clause (FreeBSD)",
        "BSD-3-Clause",
        "EPL-1.0",
        "Android Software Development Kit License",
    )

    fun findRepoRoot(): File {
        System.getProperty("weardo.repoRoot")
            ?.takeIf { it.isNotBlank() }
            ?.let { File(it) }
            ?.takeIf { it.isRepoRoot() }
            ?.let { return it.canonicalFile }

        var current: File? = File("").absoluteFile
        while (current != null) {
            if (current.isRepoRoot()) {
                return current.canonicalFile
            }
            current = current.parentFile
        }
        error("Could not locate WearDo repository root (weardo.repoRoot property or parent walk).")
    }

    private fun File.isRepoRoot(): Boolean =
        File(this, "settings.gradle.kts").isFile && File(this, "AGENTS.md").isFile

    fun requireAgentsMd(repoRoot: File): String {
        val agentsFile = File(repoRoot, "AGENTS.md")
        require(agentsFile.isFile) {
            "Missing required AGENTS.md persistent coding rules file at ${agentsFile.absolutePath}"
        }
        val text = agentsFile.readText(Charsets.UTF_8)
        require(text.isNotBlank()) {
            "AGENTS.md at ${agentsFile.absolutePath} must not be empty"
        }
        return text
    }

    fun parseVersionCatalog(tomlText: String): VersionCatalog {
        val versions = linkedMapOf<String, String>()
        val libraries = mutableListOf<CatalogLibrary>()
        val plugins = mutableListOf<CatalogPlugin>()
        var section = ""

        for ((rawSection, key, valuePart) in collectTomlKeyValues(tomlText)) {
            section = rawSection
            when (section) {
                "versions" -> {
                    val resolved = if (valuePart.startsWith("{")) {
                        val table = parseInlineTomlTable(valuePart)
                        table["strictly"] ?: table["require"] ?: table["prefer"] ?: table["version"]
                    } else {
                        unquoteTomlString(valuePart)
                    }
                    if (resolved != null) {
                        versions[key] = resolved
                    }
                }
                "libraries" -> {
                    if (valuePart.startsWith("{")) {
                        val fields = parseInlineTomlTable(valuePart)
                        val group = fields["group"]
                        val name = fields["name"]
                        val module = fields["module"]
                        val (resolvedGroup, resolvedName) = when {
                            group != null && name != null -> group to name
                            module != null && ':' in module -> {
                                module.substringBefore(':') to module.substringAfter(':')
                            }
                            else -> continue
                        }
                        val inlineVersion = fields["version"]
                            ?: fields["version.strictly"]
                            ?: fields["version.require"]
                            ?: fields["version.prefer"]
                        libraries += CatalogLibrary(
                            alias = key,
                            group = resolvedGroup,
                            name = resolvedName,
                            versionRef = fields["version.ref"],
                            inlineVersion = inlineVersion,
                        )
                    } else {
                        val parts = unquoteTomlString(valuePart)?.split(':') ?: continue
                        if (parts.size >= 2) {
                            libraries += CatalogLibrary(
                                alias = key,
                                group = parts[0],
                                name = parts[1],
                                versionRef = null,
                                inlineVersion = parts.getOrNull(2)?.takeIf { it.isNotBlank() },
                            )
                        }
                    }
                }
                "plugins" -> {
                    if (valuePart.startsWith("{")) {
                        val fields = parseInlineTomlTable(valuePart)
                        val id = fields["id"] ?: continue
                        val inlineVersion = fields["version"]
                            ?: fields["version.strictly"]
                            ?: fields["version.require"]
                            ?: fields["version.prefer"]
                        plugins += CatalogPlugin(
                            alias = key,
                            id = id,
                            versionRef = fields["version.ref"],
                            inlineVersion = inlineVersion,
                        )
                    } else {
                        val parts = unquoteTomlString(valuePart)?.split(':') ?: continue
                        plugins += CatalogPlugin(
                            alias = key,
                            id = parts[0],
                            versionRef = null,
                            inlineVersion = parts.getOrNull(1)?.takeIf { it.isNotBlank() },
                        )
                    }
                }
            }
        }
        return VersionCatalog(versions = versions, libraries = libraries, plugins = plugins)
    }

    private data class TomlEntry(
        val section: String,
        val key: String,
        val value: String,
    )

    private fun collectTomlKeyValues(tomlText: String): List<TomlEntry> {
        val entries = mutableListOf<TomlEntry>()
        var currentSection = ""
        val accumulator = StringBuilder()
        var braceDepth = 0
        var bracketDepth = 0

        for (rawLine in tomlText.lines()) {
            val cleaned = stripTomlComment(rawLine).trim()
            if (cleaned.isEmpty()) continue

            if (braceDepth == 0 && bracketDepth == 0 && accumulator.isEmpty()) {
                if (cleaned.startsWith('[') && cleaned.endsWith(']')) {
                    currentSection = cleaned.removePrefix("[").removeSuffix("]").trim()
                    continue
                }
                val eqIdx = cleaned.indexOf('=')
                if (eqIdx <= 0) continue
                accumulator.append(cleaned)
            } else {
                accumulator.append(' ').append(cleaned)
            }

            val (bDelta, sqDelta) = countTomlDelimiters(cleaned)
            braceDepth = (braceDepth + bDelta).coerceAtLeast(0)
            bracketDepth = (bracketDepth + sqDelta).coerceAtLeast(0)

            if (braceDepth == 0 && bracketDepth == 0) {
                val full = accumulator.toString()
                accumulator.clear()
                val eqIdx = full.indexOf('=')
                if (eqIdx > 0) {
                    val rawKey = full.substring(0, eqIdx).trim()
                    val key = unquoteTomlString(rawKey) ?: rawKey
                    val value = full.substring(eqIdx + 1).trim()
                    entries += TomlEntry(currentSection, key, value)
                }
            }
        }
        return entries
    }

    private fun stripTomlComment(line: String): String {
        var inDouble = false
        var inSingle = false
        var escaped = false
        for (i in line.indices) {
            val ch = line[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (inDouble) {
                if (ch == '\\') escaped = true
                else if (ch == '"') inDouble = false
            } else if (inSingle) {
                if (ch == '\'') inSingle = false
            } else {
                when (ch) {
                    '"' -> inDouble = true
                    '\'' -> inSingle = true
                    '#' -> return line.substring(0, i)
                }
            }
        }
        return line
    }

    private fun countTomlDelimiters(text: String): Pair<Int, Int> {
        var braceDelta = 0
        var bracketDelta = 0
        var inDouble = false
        var inSingle = false
        var escaped = false
        for (ch in text) {
            if (escaped) {
                escaped = false
                continue
            }
            if (inDouble) {
                if (ch == '\\') escaped = true
                else if (ch == '"') inDouble = false
            } else if (inSingle) {
                if (ch == '\'') inSingle = false
            } else {
                when (ch) {
                    '"' -> inDouble = true
                    '\'' -> inSingle = true
                    '{' -> braceDelta++
                    '}' -> braceDelta--
                    '[' -> bracketDelta++
                    ']' -> bracketDelta--
                }
            }
        }
        return braceDelta to bracketDelta
    }

    private fun parseInlineTomlTable(raw: String): Map<String, String> {
        val trimmed = raw.trim()
        val body = if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            trimmed.substring(1, trimmed.length - 1).trim()
        } else {
            trimmed
        }
        val result = linkedMapOf<String, String>()
        for (segment in splitTopLevelTomlSegments(body)) {
            val eqIdx = segment.indexOf('=')
            if (eqIdx <= 0) continue
            val rawKey = segment.substring(0, eqIdx).trim()
            val key = unquoteTomlString(rawKey) ?: rawKey
            val valuePart = segment.substring(eqIdx + 1).trim()
            if (valuePart.startsWith("{")) {
                val nested = parseInlineTomlTable(valuePart)
                for ((nk, nv) in nested) {
                    result["$key.$nk"] = nv
                }
                val richVersion = nested["strictly"] ?: nested["require"] ?: nested["prefer"] ?: nested["version"]
                if (richVersion != null) {
                    result[key] = richVersion
                }
            } else {
                unquoteTomlString(valuePart)?.let { result[key] = it }
            }
        }
        return result
    }

    private fun splitTopLevelTomlSegments(body: String): List<String> {
        val segments = mutableListOf<String>()
        val current = StringBuilder()
        var braceDepth = 0
        var bracketDepth = 0
        var inDouble = false
        var inSingle = false
        var escaped = false

        for (ch in body) {
            if (escaped) {
                current.append(ch)
                escaped = false
                continue
            }
            if (inDouble) {
                current.append(ch)
                if (ch == '\\') escaped = true
                else if (ch == '"') inDouble = false
                continue
            }
            if (inSingle) {
                current.append(ch)
                if (ch == '\'') inSingle = false
                continue
            }
            when (ch) {
                '"' -> {
                    inDouble = true
                    current.append(ch)
                }
                '\'' -> {
                    inSingle = true
                    current.append(ch)
                }
                '{' -> {
                    braceDepth++
                    current.append(ch)
                }
                '}' -> {
                    braceDepth--
                    current.append(ch)
                }
                '[' -> {
                    bracketDepth++
                    current.append(ch)
                }
                ']' -> {
                    bracketDepth--
                    current.append(ch)
                }
                ',' -> {
                    if (braceDepth == 0 && bracketDepth == 0) {
                        val item = current.toString().trim()
                        if (item.isNotEmpty()) segments += item
                        current.clear()
                    } else {
                        current.append(ch)
                    }
                }
                else -> current.append(ch)
            }
        }
        val tail = current.toString().trim()
        if (tail.isNotEmpty()) segments += tail
        return segments
    }

    private fun unquoteTomlString(raw: String): String? {
        val s = raw.trim()
        return when {
            s.length >= 2 && s.startsWith("\"") && s.endsWith("\"") -> s.substring(1, s.length - 1)
            s.length >= 2 && s.startsWith("'") && s.endsWith("'") -> s.substring(1, s.length - 1)
            else -> null
        }
    }

    fun parseThirdPartyNotices(markdown: String): List<NoticeEntry> {
        val entries = mutableListOf<NoticeEntry>()
        var inTable = false
        for (rawLine in markdown.lines()) {
            val line = rawLine.trim()
            if (line.startsWith("## 1.")) {
                inTable = true
                continue
            }
            if (inTable && line.startsWith("## ")) {
                break
            }
            if (!inTable || !line.startsWith("|")) continue
            val cells = line.split('|')
                .drop(1)
                .dropLast(1)
                .map { it.trim() }
            if (cells.size < 6) continue
            if (cells[0] == "Library" || cells[0].all { it == '-' || it == ':' }) continue
            entries += NoticeEntry(
                library = cells[0].replace("**", "").trim(),
                coordinateColumn = cells[1],
                license = cells[2],
                copyright = cells[3],
                sourceUrl = cells[4],
                modules = cells[5],
            )
        }
        return entries
    }

    fun expandCoordinateMatchers(coordinateColumn: String): List<CoordinateMatcher> {
        val backtickRegex = Regex("""`([^`]+)`""")
        val tokens = backtickRegex.findAll(coordinateColumn)
            .map { it.groupValues[1].trim() }
            .filter { ':' in it }
            .toList()
        val matchers = mutableListOf<CoordinateMatcher>()
        for (token in tokens) {
            for (expanded in expandBraceExpression(token)) {
                val parts = expanded.split(':')
                if (parts.size < 2) continue
                // Skip 2-part plugin-ID:version tokens (handled by expandPluginMatchers)
                if (parts.size == 2 && parts[1].trim().firstOrNull()?.isDigit() == true) {
                    continue
                }
                val group = parts[0].trim()
                val nameExpr = parts[1].trim()
                val version = parts.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
                if (nameExpr == "*") {
                    matchers += CoordinateMatcher(group, namePrefix = "", exactName = null, version = version)
                } else if (nameExpr.endsWith("*")) {
                    matchers += CoordinateMatcher(
                        group = group,
                        namePrefix = nameExpr.removeSuffix("*"),
                        exactName = null,
                        version = version,
                    )
                } else {
                    matchers += CoordinateMatcher(
                        group = group,
                        namePrefix = nameExpr,
                        exactName = nameExpr,
                        version = version,
                    )
                }
            }
        }
        return matchers
    }

    fun expandPluginMatchers(coordinateColumn: String): List<PluginMatcher> {
        val backtickRegex = Regex("""`([^`]+)`""")
        val tokens = backtickRegex.findAll(coordinateColumn)
            .map { it.groupValues[1].trim() }
            .toList()
        val matchers = mutableListOf<PluginMatcher>()
        for (token in tokens) {
            for (expanded in expandBraceExpression(token)) {
                val parts = expanded.split(':')
                when {
                    parts.size == 2 && parts[1].trim().firstOrNull()?.isDigit() == true -> {
                        matchers += PluginMatcher(id = parts[0].trim(), version = parts[1].trim())
                    }
                    parts.size == 1 && '.' in parts[0] -> {
                        matchers += PluginMatcher(id = parts[0].trim(), version = null)
                    }
                }
            }
        }
        return matchers
    }

    private fun expandBraceExpression(expr: String): List<String> {
        val openIdx = expr.indexOf('{')
        if (openIdx < 0) return listOf(expr)
        val closeIdx = expr.indexOf('}', startIndex = openIdx)
        if (closeIdx < 0) return listOf(expr)
        val prefix = expr.substring(0, openIdx)
        val suffix = expr.substring(closeIdx + 1)
        val options = expr.substring(openIdx + 1, closeIdx).split(',').map { it.trim() }
        return options.flatMap { opt -> expandBraceExpression("$prefix$opt$suffix") }
    }

    fun validateNoticesAgainstCatalog(
        catalog: VersionCatalog,
        notices: List<NoticeEntry>,
    ): List<String> {
        val matchers = notices.flatMap { expandCoordinateMatchers(it.coordinateColumn) }
        val pluginMatchers = notices.flatMap { expandPluginMatchers(it.coordinateColumn) }
        val hasComposeBom = matchers.any {
            it.group == "androidx.compose" && it.exactName == "compose-bom"
        }
        val missing = mutableListOf<String>()

        for (lib in catalog.libraries) {
            val resolvedVersion = lib.resolvedVersion(catalog.versions)
            val unresolvedRef = lib.inlineVersion == null && lib.versionRef != null && resolvedVersion == null
            val directlyMatched = matchers.any {
                it.matches(
                    lib.group,
                    lib.name,
                    resolvedVersion,
                    requireVersionMatch = true,
                    unresolvedVersionRef = unresolvedRef,
                )
            }
            val bomComposeMatched = hasComposeBom &&
                !unresolvedRef &&
                resolvedVersion == null &&
                lib.group in COMPOSE_BOM_MANAGED_GROUPS
            if (!directlyMatched && !bomComposeMatched) {
                missing += "${lib.group}:${lib.name}:${resolvedVersion ?: if (unresolvedRef) "unresolved(${lib.versionRef})" else "BOM"}"
            }
        }

        for (plugin in catalog.plugins) {
            val resolvedVersion = plugin.resolvedVersion(catalog.versions)
            val unresolvedRef = plugin.inlineVersion == null && plugin.versionRef != null && resolvedVersion == null
            val directPluginMatch = pluginMatchers.any {
                it.matches(plugin.id, resolvedVersion, unresolvedVersionRef = unresolvedRef)
            }
            val mappedCoordinateMatch = when {
                plugin.id in ANDROID_PLUGIN_IDS -> matchers.any {
                    it.matches(
                        "com.android.tools.build",
                        "gradle",
                        resolvedVersion,
                        requireVersionMatch = true,
                        unresolvedVersionRef = unresolvedRef,
                    )
                }
                plugin.id.startsWith("org.jetbrains.kotlin.") -> {
                    val suffix = plugin.id.removePrefix("org.jetbrains.kotlin.")
                    matchers.any {
                        it.matches(
                            "org.jetbrains.kotlin",
                            suffix,
                            resolvedVersion,
                            requireVersionMatch = true,
                            unresolvedVersionRef = unresolvedRef,
                        )
                    }
                }
                plugin.id == "com.google.devtools.ksp" -> matchers.any {
                    it.matches(
                        "com.google.devtools.ksp",
                        "symbol-processing-gradle-plugin",
                        resolvedVersion,
                        requireVersionMatch = true,
                        unresolvedVersionRef = unresolvedRef,
                    )
                }
                else -> false
            }
            if (!directPluginMatch && !mappedCoordinateMatch) {
                missing += "plugin:${plugin.id}:${resolvedVersion ?: if (unresolvedRef) "unresolved(${plugin.versionRef})" else "unspecified"}"
            }
        }
        return missing
    }

    fun detectForbiddenGplArtifacts(coordinatesOrPaths: Iterable<String>): List<String> =
        coordinatesOrPaths.filter { FORBIDDEN_COPYLEFT_ARTIFACT_REGEX.containsMatchIn(it) }

    fun inspectJarLicenseContents(jarFiles: Iterable<File>): List<String> {
        val violations = mutableListOf<String>()
        for (jarFile in jarFiles) {
            if (!jarFile.isFile || !jarFile.extension.equals("jar", ignoreCase = true)) continue
            JarFile(jarFile).use { jar ->
                val entries = jar.entries()
                while (entries.hasMoreElements()) {
                    val jarEntry = entries.nextElement()
                    if (jarEntry.isDirectory) continue
                    val entryName = jarEntry.name
                    if (!isLicenseNoticeOrCopyingEntry(entryName)) continue

                    if (FORBIDDEN_COPYLEFT_ARTIFACT_REGEX.containsMatchIn(entryName)) {
                        violations += "${jarFile.name}::$entryName (filename)"
                        continue
                    }

                    val text = jar.getInputStream(jarEntry).use { input ->
                        val bytes = input.readNBytes(512 * 1024)
                        if (bytes.isEmpty()) "" else String(bytes, Charsets.UTF_8)
                    }
                    if (hasForbiddenCopyleftLicenseText(text)) {
                        violations += "${jarFile.name}::$entryName (copyleft license text)"
                    }
                }
            }
        }
        return violations
    }

    private fun hasForbiddenCopyleftLicenseText(text: String): Boolean {
        val hasCopyleftMatch = FORBIDDEN_COPYLEFT_CONTENT_PATTERNS.any { it.containsMatchIn(text) }
        if (!hasCopyleftMatch) return false

        // Dual-licensed CDDL + GPLv2 with Classpath Exception (e.g., javax.annotation-api)
        // is permissive under CDDL election as long as GPLv3 / AGPLv3 / LGPL is absent.
        val isCddlWithClasspathException =
            text.contains("COMMON DEVELOPMENT AND DISTRIBUTION LICENSE (CDDL)", ignoreCase = true) &&
                text.contains("\"CLASSPATH\" EXCEPTION TO THE GPL VERSION 2", ignoreCase = true) &&
                !text.contains("GNU AFFERO GENERAL PUBLIC LICENSE", ignoreCase = true) &&
                !text.contains("GNU LESSER GENERAL PUBLIC LICENSE", ignoreCase = true) &&
                !Regex("""GNU\s+GENERAL\s+PUBLIC\s+LICENSE\s*(?:\(GPL\)\s*)?Version\s+3""", RegexOption.IGNORE_CASE)
                    .containsMatchIn(text)
        return !isCddlWithClasspathException
    }

    private fun isLicenseNoticeOrCopyingEntry(entryName: String): Boolean {
        val normalized = entryName.replace('\\', '/')
        val fileName = normalized.substringAfterLast('/')
        val inMetaInf = normalized.startsWith("META-INF/", ignoreCase = true)
        val atRoot = '/' !in normalized
        if (!inMetaInf && !atRoot) return false
        return fileName.startsWith("LICENSE", ignoreCase = true) ||
            fileName.startsWith("COPYING", ignoreCase = true) ||
            fileName.startsWith("NOTICE", ignoreCase = true)
    }

    fun parseSettingsModules(repoRoot: File): ParsedSettings {
        val settingsFile = File(repoRoot, "settings.gradle.kts")
        val text = settingsFile.readText(Charsets.UTF_8)
        val rootName = Regex("""rootProject\.name\s*=\s*"([^"]+)"""")
            .find(text)?.groupValues?.get(1)
        val included = Regex("""include\(\s*"([^"]+)"\s*\)""")
            .findAll(text)
            .map { it.groupValues[1] }
            .toList()
        val projectDirs = Regex("""project\(\s*"([^"]+)"\s*\)\.projectDir\s*=\s*file\(\s*"([^"]+)"\s*\)""")
            .findAll(text)
            .associate { it.groupValues[1] to File(repoRoot, it.groupValues[2]) }
        val modules = linkedMapOf<String, SettingsModule>()
        for (path in included) {
            val defaultDir = File(repoRoot, path.trimStart(':').replace(':', File.separatorChar))
            modules[path] = SettingsModule(path, projectDirs[path] ?: defaultDir)
        }
        return ParsedSettings(rootProjectName = rootName, includedPaths = included, modules = modules)
    }

    fun findAndroidModules(settings: ParsedSettings): List<SettingsModule> =
        settings.modules.values.filter { module ->
            val buildFile = File(module.projectDir, "build.gradle.kts")
            if (!buildFile.isFile) return@filter false
            val text = buildFile.readText(Charsets.UTF_8)
            text.contains("libs.plugins.android.application") ||
                text.contains("libs.plugins.android.library") ||
                text.contains("com.android.application") ||
                text.contains("com.android.library")
        }

    fun findAndroidApplicationModules(settings: ParsedSettings): List<SettingsModule> =
        settings.modules.values.filter { module ->
            val buildFile = File(module.projectDir, "build.gradle.kts")
            if (!buildFile.isFile) return@filter false
            val text = buildFile.readText(Charsets.UTF_8)
            text.contains("libs.plugins.android.application") ||
                text.contains("com.android.application")
        }

    fun scanSourceFiles(
        dir: File,
        extensions: Set<String> = setOf("kt", "java"),
    ): List<File> {
        if (!dir.exists()) return emptyList()
        return dir.walkTopDown()
            .onEnter { sub -> sub.name != "build" && sub.name != ".gradle" }
            .filter { file -> file.isFile && file.extension.lowercase() in extensions }
            .toList()
    }

    fun findImports(file: File): List<String> =
        file.readLines(Charsets.UTF_8)
            .map { it.trim() }
            .filter { it.startsWith("import ") }
            .map { it.removePrefix("import ").substringBefore(' ').trim().removeSuffix(";") }

    fun readApplicationId(buildGradleFile: File): String? {
        val text = buildGradleFile.readText(Charsets.UTF_8)
        return Regex("""applicationId\s*=\s*"([^"]+)"""")
            .find(text)?.groupValues?.get(1)
    }

    fun validateApplicationIds(appIdsByModule: Map<String, String?>): List<String> {
        val errors = mutableListOf<String>()
        val missing = appIdsByModule.filterValues { it.isNullOrBlank() }.keys
        if (missing.isNotEmpty()) {
            errors += "Missing applicationId in modules: $missing"
        }
        val distinct = appIdsByModule.values.filterNotNull().distinct()
        if (distinct.size > 1) {
            errors += "Mismatched applicationId values across modules: $appIdsByModule"
        }
        return errors
    }

    fun classpathEntries(): List<File> =
        (System.getProperty("java.class.path") ?: "")
            .split(File.pathSeparator)
            .filter { it.isNotBlank() }
            .map { File(it) }

    fun scanClasspathJars(): List<String> =
        classpathEntries()
            .filter { it.isFile && it.extension.equals("jar", ignoreCase = true) }
            .map { it.absolutePath }

    fun collectClasspathMetaInfLicenseEntries(): Map<String, List<String>> {
        val occurrences = linkedMapOf<String, MutableList<String>>()
        for (entry in classpathEntries()) {
            if (!entry.isFile || !entry.extension.equals("jar", ignoreCase = true)) continue
            JarFile(entry).use { jar ->
                val entries = jar.entries()
                while (entries.hasMoreElements()) {
                    val jarEntry = entries.nextElement()
                    val name = jarEntry.name
                    if (!jarEntry.isDirectory && isLicenseNoticeOrCopyingEntry(name)) {
                        occurrences.getOrPut(name) { mutableListOf() }.add(entry.name)
                    }
                }
            }
        }
        return occurrences
    }
}
