package org.aralozkaya.weardo.e2e.tests

import com.google.common.truth.Truth.assertThat
import org.aralozkaya.weardo.e2e.harness.RepoInspectionHelper
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/**
 * F2: Third-Party Attribution & License Compliance (T1-F2-01..06, T2-F2-01..06, T3-01, T3-02).
 */
class F2LicensingAndAttributionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun t1_f2_01_thirdPartyNoticesCoversEveryLibraryInVersionCatalog() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val catalog = RepoInspectionHelper.parseVersionCatalog(
            File(repoRoot, "gradle/libs.versions.toml").readText(Charsets.UTF_8),
        )
        val notices = RepoInspectionHelper.parseThirdPartyNotices(
            File(repoRoot, "docs/THIRD_PARTY_NOTICES.md").readText(Charsets.UTF_8),
        )

        assertThat(notices).isNotEmpty()
        val missing = RepoInspectionHelper.validateNoticesAgainstCatalog(catalog, notices)
        assertThat(missing).isEmpty()
    }

    @Test
    fun t1_f2_02_zeroCopyleftLibrariesInVersionCatalogOrClasspath() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val catalog = RepoInspectionHelper.parseVersionCatalog(
            File(repoRoot, "gradle/libs.versions.toml").readText(Charsets.UTF_8),
        )

        val declaredCoordinates = catalog.libraries.map { it.coordinate } +
            catalog.plugins.map { it.id }
        assertThat(RepoInspectionHelper.detectForbiddenGplArtifacts(declaredCoordinates)).isEmpty()

        val jars = RepoInspectionHelper.scanClasspathJars()
        assertThat(jars).isNotEmpty()
        assertThat(RepoInspectionHelper.detectForbiddenGplArtifacts(jars)).isEmpty()
    }

    @Test
    fun t1_f2_03_coreLibrariesHaveAccurateSpdxLicensesInNotices() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val notices = RepoInspectionHelper.parseThirdPartyNotices(
            File(repoRoot, "docs/THIRD_PARTY_NOTICES.md").readText(Charsets.UTF_8),
        )

        fun licenseFor(group: String, name: String): String {
            val match = notices.firstOrNull { entry ->
                RepoInspectionHelper.expandCoordinateMatchers(entry.coordinateColumn)
                    .any { it.matches(group, name, null) }
            }
            assertThat(match).isNotNull()
            return match!!.license
        }

        assertThat(licenseFor("com.squareup.okhttp3", "okhttp")).isEqualTo("Apache-2.0")
        assertThat(licenseFor("net.sf.biweekly", "biweekly")).isEqualTo("BSD-2-Clause (FreeBSD)")
        assertThat(licenseFor("androidx.room", "room-runtime")).isEqualTo("Apache-2.0")
        assertThat(licenseFor("androidx.work", "work-runtime-ktx")).isEqualTo("Apache-2.0")
        assertThat(licenseFor("androidx.compose", "compose-bom")).isEqualTo("Apache-2.0")
        assertThat(licenseFor("org.robolectric", "robolectric")).isEqualTo("MIT")
        assertThat(licenseFor("junit", "junit")).isEqualTo("EPL-1.0")
    }

    @Test
    fun t1_f2_04_noticesContainValidUpstreamUrlsAndLicenseTexts() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val noticesText = File(repoRoot, "docs/THIRD_PARTY_NOTICES.md").readText(Charsets.UTF_8)
        val entries = RepoInspectionHelper.parseThirdPartyNotices(noticesText)

        for (entry in entries) {
            assertThat(entry.copyright).isNotEmpty()
            assertThat(entry.sourceUrl).startsWith("https://")
        }

        assertThat(noticesText).contains("### 2.1 BSD-2-Clause (FreeBSD)")
        assertThat(noticesText).contains("### 2.2 MIT License")
        assertThat(noticesText).contains("https://www.apache.org/licenses/LICENSE-2.0")
        assertThat(noticesText).contains("https://www.eclipse.org/legal/epl-v10.html")
    }

    @Test
    fun t1_f2_05_licenseComplianceAuditPassesWithZeroUnattributedArtifacts() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val catalog = RepoInspectionHelper.parseVersionCatalog(
            File(repoRoot, "gradle/libs.versions.toml").readText(Charsets.UTF_8),
        )
        val noticesText = File(repoRoot, "docs/THIRD_PARTY_NOTICES.md").readText(Charsets.UTF_8)
        val notices = RepoInspectionHelper.parseThirdPartyNotices(noticesText)

        assertThat(RepoInspectionHelper.validateNoticesAgainstCatalog(catalog, notices)).isEmpty()
        assertThat(RepoInspectionHelper.detectForbiddenGplArtifacts(RepoInspectionHelper.scanClasspathJars())).isEmpty()
        assertThat(notices.filter { it.license !in RepoInspectionHelper.ALLOWED_NOTICE_LICENSES }).isEmpty()
    }

    @Test
    fun t2_f2_01_syntheticGplArtifactsAreRejectedImmediately() {
        val syntheticCoords = listOf(
            "com.squareup.okhttp3:okhttp:5.3.2",
            "at.bitfire:ical4android:1.0.0",
            "com.github.bitfireAT:dav4jvm:2.2",
            "at.bitfire:cert4android:1.0.0",
            "org.dmfs:lib-recur:0.12.2",
            "org.example:some-gplv3-lib:0.1",
        )
        val violations = RepoInspectionHelper.detectForbiddenGplArtifacts(syntheticCoords)
        assertThat(violations).containsExactly(
            "at.bitfire:ical4android:1.0.0",
            "com.github.bitfireAT:dav4jvm:2.2",
            "at.bitfire:cert4android:1.0.0",
            "org.dmfs:lib-recur:0.12.2",
            "org.example:some-gplv3-lib:0.1",
        )
    }

    @Test
    fun t2_f2_02_syntheticUnattributedCatalogEntryFailsValidation() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val notices = RepoInspectionHelper.parseThirdPartyNotices(
            File(repoRoot, "docs/THIRD_PARTY_NOTICES.md").readText(Charsets.UTF_8),
        )
        val augmentedToml = File(repoRoot, "gradle/libs.versions.toml").readText(Charsets.UTF_8) + """

            [libraries]
            unattributed-lib = { group = "com.example", name = "mystery-sdk", version = "9.9.9" }
            multiline-rich-lib = {
                group = "at.bitfire",
                name = "cert4android",
                version = { strictly = "1.0.0" }
            }
            unattributed-compose-xr = { group = "androidx.compose.xr", name = "xr-anything" }

            [plugins]
            unattributed-plugin = { id = "com.example.mystery-plugin", version = { require = "2.1.0" } }
        """.trimIndent()
        val catalog = RepoInspectionHelper.parseVersionCatalog(augmentedToml)

        val missing = RepoInspectionHelper.validateNoticesAgainstCatalog(catalog, notices)
        assertThat(missing).contains("com.example:mystery-sdk:9.9.9")
        assertThat(missing).contains("at.bitfire:cert4android:1.0.0")
        assertThat(missing).contains("androidx.compose.xr:xr-anything:BOM")
        assertThat(missing).contains("plugin:com.example.mystery-plugin:2.1.0")
    }

    @Test
    fun t2_f2_03_resolvedClasspathJarsContainZeroCopyleftTransitives() {
        val jars = RepoInspectionHelper.scanClasspathJars()
        assertThat(jars).isNotEmpty()
        val copyleft = RepoInspectionHelper.detectForbiddenGplArtifacts(jars)
        assertThat(copyleft).isEmpty()
    }

    @Test
    fun t2_f2_04_allSpdxLabelsInNoticesArePermissiveAndValid() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val notices = RepoInspectionHelper.parseThirdPartyNotices(
            File(repoRoot, "docs/THIRD_PARTY_NOTICES.md").readText(Charsets.UTF_8),
        )

        val invalid = notices.filter { it.license !in RepoInspectionHelper.ALLOWED_NOTICE_LICENSES }
        assertThat(invalid).isEmpty()
    }

    @Test
    fun t2_f2_05_noticesContainZeroUnresolvedPlaceholders() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val noticesText = File(repoRoot, "docs/THIRD_PARTY_NOTICES.md").readText(Charsets.UTF_8)

        assertThat(noticesText).doesNotContain("[TBD]")
        assertThat(noticesText).doesNotContain("TODO")
        assertThat(noticesText).doesNotContain("FIXME")
    }

    @Test
    fun t2_f2_06_runtimeClasspathMetaInfLicenseMetadataContainsNoGplAndGradlePackagingHygiene() {
        val metaInfLicenses = RepoInspectionHelper.collectClasspathMetaInfLicenseEntries()
        assertThat(metaInfLicenses).isNotEmpty()

        // Verify no classpath JAR carries a GPL/AGPL-named META-INF license file OR copyleft license contents
        val forbiddenMetaInfNames = RepoInspectionHelper.detectForbiddenGplArtifacts(metaInfLicenses.keys)
        assertThat(forbiddenMetaInfNames).isEmpty()

        val contentViolations = RepoInspectionHelper.inspectJarLicenseContents(RepoInspectionHelper.classpathEntries())
        assertThat(contentViolations).isEmpty()

        // Non-tautological self-check: a synthetic JAR carrying GPLv3 text inside META-INF/LICENSE.txt MUST be caught
        val syntheticGplJar = File(tempFolder.newFolder("jar_probe"), "helper-1.0.jar")
        JarOutputStream(FileOutputStream(syntheticGplJar)).use { jos ->
            jos.putNextEntry(JarEntry("META-INF/LICENSE.txt"))
            jos.write("GNU GENERAL PUBLIC LICENSE\nVersion 3, 29 June 2007\n".toByteArray(Charsets.UTF_8))
            jos.closeEntry()
        }
        val syntheticViolations = RepoInspectionHelper.inspectJarLicenseContents(listOf(syntheticGplJar))
        assertThat(syntheticViolations).containsExactly("helper-1.0.jar::META-INF/LICENSE.txt (copyleft license text)")

        // Verify shared build scripts do not fail or embed banned legacy packaging exclusions
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val settings = RepoInspectionHelper.parseSettingsModules(repoRoot)
        for (path in settings.includedPaths) {
            val buildFile = File(settings.modules.getValue(path).projectDir, "build.gradle.kts")
            val text = buildFile.readText(Charsets.UTF_8)
            assertThat(text).doesNotContain("packagingOptions")
        }
    }

    @Test
    fun t3_01_agentsRulesCatalogAndNoticesAreMutuallyConsistent() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val agentsMd = RepoInspectionHelper.requireAgentsMd(repoRoot)
        val noticesText = File(repoRoot, "docs/THIRD_PARTY_NOTICES.md").readText(Charsets.UTF_8)
        val catalog = RepoInspectionHelper.parseVersionCatalog(
            File(repoRoot, "gradle/libs.versions.toml").readText(Charsets.UTF_8),
        )
        val notices = RepoInspectionHelper.parseThirdPartyNotices(noticesText)

        for (forbidden in listOf("ical4android", "dav4jvm", "davx5-ose")) {
            assertThat(agentsMd).contains(forbidden)
            assertThat(noticesText).contains(forbidden)
            assertThat(catalog.libraries.any { forbidden in it.coordinate }).isFalse()
        }
        assertThat(agentsMd).contains("docs/THIRD_PARTY_NOTICES.md")
        assertThat(RepoInspectionHelper.validateNoticesAgainstCatalog(catalog, notices)).isEmpty()
    }

    @Test
    fun t1_f2_06_thirdPartyNoticesCreditsDavx5AndDmfsTasksContractWithoutGplLinkage() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val noticesText = File(repoRoot, "docs/THIRD_PARTY_NOTICES.md").readText(Charsets.UTF_8)
        val catalog = RepoInspectionHelper.parseVersionCatalog(
            File(repoRoot, "gradle/libs.versions.toml").readText(Charsets.UTF_8),
        )

        // Opaque-box contract: docs/THIRD_PARTY_NOTICES.md must explicitly attribute DAVx⁵ / org.dmfs.tasks
        // contract inspiration while keeping GPLv3 libraries completely unlinked.
        assertThat(noticesText).contains("org.dmfs.tasks")
        val mentionsDavx5 = noticesText.contains("DAVx5", ignoreCase = true) ||
            noticesText.contains("DAVx⁵", ignoreCase = true)
        assertThat(mentionsDavx5).isTrue()

        val declaredCoordinates = catalog.libraries.map { it.coordinate } + catalog.plugins.map { it.id }
        assertThat(RepoInspectionHelper.detectForbiddenGplArtifacts(declaredCoordinates)).isEmpty()
        assertThat(RepoInspectionHelper.detectForbiddenGplArtifacts(RepoInspectionHelper.scanClasspathJars())).isEmpty()
    }

    @Test
    fun t3_02_allDeclaredAndResolvedModuleDependenciesArePermissiveAndAttributed() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val catalog = RepoInspectionHelper.parseVersionCatalog(
            File(repoRoot, "gradle/libs.versions.toml").readText(Charsets.UTF_8),
        )
        val noticesText = File(repoRoot, "docs/THIRD_PARTY_NOTICES.md").readText(Charsets.UTF_8)
        val notices = RepoInspectionHelper.parseThirdPartyNotices(noticesText)
        val settings = RepoInspectionHelper.parseSettingsModules(repoRoot)

        assertThat(RepoInspectionHelper.validateNoticesAgainstCatalog(catalog, notices)).isEmpty()
        assertThat(notices.filter { it.license !in RepoInspectionHelper.ALLOWED_NOTICE_LICENSES }).isEmpty()

        val libraryByKotlinAlias = catalog.libraries.associateBy { lib ->
            lib.alias.replace('-', '.')
        }
        val libsRefRegex = Regex("""libs\.([a-zA-Z0-9_.]+)""")

        val unattributedModuleRefs = mutableListOf<String>()
        for (modulePath in settings.includedPaths) {
            val buildFile = File(settings.modules.getValue(modulePath).projectDir, "build.gradle.kts")
            val text = buildFile.readText(Charsets.UTF_8)
            for (match in libsRefRegex.findAll(text)) {
                val ref = match.groupValues[1]
                if (ref.startsWith("plugins.")) continue
                val lib = libraryByKotlinAlias[ref] ?: continue
                if (RepoInspectionHelper.FORBIDDEN_COPYLEFT_ARTIFACT_REGEX.containsMatchIn(lib.coordinate)) {
                    unattributedModuleRefs += "$modulePath -> forbidden ${lib.coordinate}"
                }
            }
        }
        assertThat(unattributedModuleRefs).isEmpty()

        val jars = RepoInspectionHelper.classpathEntries()
            .filter { it.isFile && it.extension.equals("jar", ignoreCase = true) }
        assertThat(jars).isNotEmpty()
        assertThat(RepoInspectionHelper.detectForbiddenGplArtifacts(jars.map { it.absolutePath })).isEmpty()
        assertThat(RepoInspectionHelper.inspectJarLicenseContents(jars)).isEmpty()
    }
}
