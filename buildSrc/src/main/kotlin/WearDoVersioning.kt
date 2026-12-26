import org.gradle.api.Project

data class AppVersionInfo(
    val versionName: String,
    val versionCode: Int,
    val normalizedTag: String,
    val isLocalDev: Boolean,
)

object WearDoVersioning {
    private val WRAPPER_PREFIX_REGEX = Regex(
        pattern = "^(?:release|rel|version|ver|weardo|app|tag)[\\-_/]+",
        option = RegexOption.IGNORE_CASE,
    )
    private val PREFIX_CHANNEL_SEP_REGEX = Regex(
        pattern = "^(?<ch>alpha|beta|rc|preview|pre|canary|nightly|snapshot|dev|a|b)(?:[.\\-_]?(?<num>\\d+))?[\\-_/]+(?<rest>.+)$",
        option = RegexOption.IGNORE_CASE,
    )
    private val PREFIX_CHANNEL_GLUED_REGEX = Regex(
        pattern = "^(?<ch>alpha|beta|rc|preview|pre|canary|nightly|snapshot|dev)(?<rest>v?\\d+(?:\\.\\d+){1,2}.*)$",
        option = RegexOption.IGNORE_CASE,
    )
    private val VERSION_CORE_REGEX = Regex(
        pattern = "^(?<maj>\\d+)(?:\\.(?<min>\\d+))?(?:\\.(?<pat>\\d+))?(?<suf>.*)$",
    )
    private val SUFFIX_CHANNEL_REGEX = Regex(
        pattern = "^[.\\-_]*(?<ch>alpha|beta|rc|preview|pre|canary|nightly|snapshot|dev|a|b)(?:[.\\-_]?(?<num>\\d+))?",
        option = RegexOption.IGNORE_CASE,
    )

    fun resolve(project: Project): AppVersionInfo {
        val envReleaseTag = project.providers.environmentVariable("RELEASE_TAG")
            .orNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val eventName = project.providers.environmentVariable("GITHUB_EVENT_NAME")
            .orNull
            ?.trim()
        val refName = project.providers.environmentVariable("GITHUB_REF_NAME")
            .orNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        val releaseTag = envReleaseTag ?: if (eventName == "release") refName else null
        if (releaseTag != null) {
            return normalize(rawTag = releaseTag, isLocalDev = false)
        }

        val latestGitTag = runCatching {
            project.providers.exec {
                isIgnoreExitValue = true
                commandLine("git", "describe", "--tags", "--abbrev=0")
            }.standardOutput.asText.map { it.trim() }.orNull
        }.getOrNull()

        return normalize(rawTag = latestGitTag, isLocalDev = true)
    }

    fun normalize(rawTag: String?, isLocalDev: Boolean): AppVersionInfo {
        val cleaned = rawTag
            ?.trim()
            ?.removePrefix("refs/tags/")
            ?.substringBefore('+')
            ?.trim()
            .orEmpty()

        if (cleaned.isEmpty()) {
            val baseName = "0.0.0"
            return AppVersionInfo(
                versionName = if (isLocalDev) "$baseName-dev" else baseName,
                versionCode = 1,
                normalizedTag = baseName,
                isLocalDev = isLocalDev,
            )
        }

        var working = cleaned
        while (true) {
            val stripped = WRAPPER_PREFIX_REGEX.replace(working, "")
            if (stripped == working) break
            working = stripped
        }

        var channel: String? = null
        var preNumber: Int? = null

        val sepMatch = PREFIX_CHANNEL_SEP_REGEX.matchEntire(working)
        val gluedMatch = if (sepMatch == null) PREFIX_CHANNEL_GLUED_REGEX.matchEntire(working) else null

        if (sepMatch != null) {
            channel = canonicalizeChannel(sepMatch.groups["ch"]!!.value)
            preNumber = sepMatch.groups["num"]?.value?.toIntOrNull()
            working = sepMatch.groups["rest"]!!.value
        } else if (gluedMatch != null) {
            channel = canonicalizeChannel(gluedMatch.groups["ch"]!!.value)
            working = gluedMatch.groups["rest"]!!.value
        }

        // Strip wrapper prefixes again in case of e.g. "alpha-release/v1.2.3"
        while (true) {
            val stripped = WRAPPER_PREFIX_REGEX.replace(working, "")
            if (stripped == working) break
            working = stripped
        }

        // Strip leading 'v' / 'V' before numeric version
        if (working.length >= 2 && (working[0] == 'v' || working[0] == 'V') && working[1].isDigit()) {
            working = working.substring(1)
        }

        val coreMatch = VERSION_CORE_REGEX.matchEntire(working)
        if (coreMatch == null) {
            val fallback = "0.0.0"
            return AppVersionInfo(
                versionName = if (isLocalDev) "$fallback-dev" else fallback,
                versionCode = 1,
                normalizedTag = fallback,
                isLocalDev = isLocalDev,
            )
        }

        val major = coreMatch.groups["maj"]!!.value.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val minor = coreMatch.groups["min"]?.value?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val patch = coreMatch.groups["pat"]?.value?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val suffix = coreMatch.groups["suf"]?.value.orEmpty().trim()

        if (channel == null && suffix.isNotEmpty()) {
            val suffixMatch = SUFFIX_CHANNEL_REGEX.find(suffix)
            if (suffixMatch != null) {
                channel = canonicalizeChannel(suffixMatch.groups["ch"]!!.value)
                preNumber = suffixMatch.groups["num"]?.value?.toIntOrNull()
            }
        }

        val core = "$major.$minor.$patch"
        val normalizedTag = when {
            channel != null && preNumber != null -> "$core-$channel.$preNumber"
            channel != null -> "$core-$channel"
            else -> core
        }

        val versionName = when {
            !isLocalDev -> normalizedTag
            normalizedTag.endsWith("-dev") || channel == "dev" -> normalizedTag
            else -> "$normalizedTag-dev"
        }

        val versionCode = computeVersionCode(major, minor, patch, channel, preNumber)
        return AppVersionInfo(
            versionName = versionName,
            versionCode = versionCode,
            normalizedTag = normalizedTag,
            isLocalDev = isLocalDev,
        )
    }

    private fun canonicalizeChannel(raw: String): String = when (raw.lowercase()) {
        "a", "alpha" -> "alpha"
        "b", "beta" -> "beta"
        "rc" -> "rc"
        "pre" -> "pre"
        "preview" -> "preview"
        "canary" -> "canary"
        "nightly" -> "nightly"
        "snapshot" -> "snapshot"
        "dev" -> "dev"
        else -> raw.lowercase()
    }

    private fun computeVersionCode(
        major: Int,
        minor: Int,
        patch: Int,
        channel: String?,
        preNumber: Int?,
    ): Int {
        require(major in 0..200) {
            "Major version $major exceeds supported versionCode range (0..200)."
        }
        require(minor in 0..99) {
            "Minor version $minor exceeds supported versionCode range (0..99)."
        }
        require(patch in 0..99) {
            "Patch version $patch exceeds supported versionCode range (0..99)."
        }
        val base = ((major * 100 + minor) * 100 + patch) * 1000
        val n = preNumber ?: 0
        require(n >= 0) {
            "Prerelease number $n must be non-negative."
        }
        val stageOffset = when (channel) {
            "dev", "snapshot", "nightly", "canary" -> {
                require(n in 0..99) {
                    "Prerelease number $n for channel '$channel' exceeds supported versionCode range (0..99)."
                }
                100 + n
            }
            "alpha" -> {
                require(n in 0..199) {
                    "Prerelease number $n for channel '$channel' exceeds supported versionCode range (0..199)."
                }
                200 + n
            }
            "beta" -> {
                require(n in 0..199) {
                    "Prerelease number $n for channel '$channel' exceeds supported versionCode range (0..199)."
                }
                400 + n
            }
            "pre", "preview" -> {
                require(n in 0..99) {
                    "Prerelease number $n for channel '$channel' exceeds supported versionCode range (0..99)."
                }
                600 + n
            }
            "rc" -> {
                require(n in 0..199) {
                    "Prerelease number $n for channel '$channel' exceeds supported versionCode range (0..199)."
                }
                700 + n
            }
            null -> 900
            else -> {
                require(n in 0..49) {
                    "Prerelease number $n for channel '$channel' exceeds supported versionCode range (0..49)."
                }
                50 + n
            }
        }
        val code = base + stageOffset
        require(code in 1..2_100_000_000) {
            "Computed versionCode $code is outside supported Android range (1..2100000000)."
        }
        return code
    }
}
