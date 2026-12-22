package org.aralozkaya.weardo.e2e.tests

import com.google.common.truth.Truth.assertThat
import org.aralozkaya.weardo.e2e.harness.RepoInspectionHelper
import org.aralozkaya.weardo.shared.sync.WearDataLayerContract
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException

/**
 * F17 (Core Compliance & Packaging): Rules/Notices audit, zero GPLv3/copyleft verification,
 * aligned applicationId, watch capability XML, and no legacy wearApp APK embedding
 * (`T1-F17-01`, `T1-F17-02`, `T1-F17-06`, `T2-F17-01`, `T2-F17-02`, `T2-F17-06`, `T3-01`, `T3-03`).
 */
class F17ComplianceAndPackagingCoreTest {

    private fun parseXmlRoot(file: File): Element {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isXIncludeAware = false
            isExpandEntityReferences = false
            try {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            } catch (_: ParserConfigurationException) {
            }
        }
        return factory.newDocumentBuilder().parse(file).documentElement
    }

    @Test
    fun t1_f17_01_agentsMdAndThirdPartyNoticesExistWithRequiredContracts() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val agentsMd = RepoInspectionHelper.requireAgentsMd(repoRoot)
        val noticesFile = File(repoRoot, "docs/THIRD_PARTY_NOTICES.md")
        assertThat(noticesFile.isFile).isTrue()
        val noticesText = noticesFile.readText(Charsets.UTF_8)
        val notices = RepoInspectionHelper.parseThirdPartyNotices(noticesText)

        assertThat(agentsMd).contains("## 5. Third-Party Licensing & Attribution Rules")
        assertThat(notices).isNotEmpty()
        assertThat(noticesText).contains("## 1. Dependency Attribution Table")
        assertThat(noticesText).contains("## 2. License Texts & Copyright Notices")
    }

    @Test
    fun t1_f17_02_versionCatalogAndResolvedClasspathsContainZeroCopyleft() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val catalog = RepoInspectionHelper.parseVersionCatalog(
            File(repoRoot, "gradle/libs.versions.toml").readText(Charsets.UTF_8),
        )
        val coords = catalog.libraries.map { it.coordinate } + catalog.plugins.map { it.id }
        assertThat(RepoInspectionHelper.detectForbiddenGplArtifacts(coords)).isEmpty()

        val jars = RepoInspectionHelper.classpathEntries()
            .filter { it.isFile && it.extension.equals("jar", ignoreCase = true) }
        assertThat(jars).isNotEmpty()
        assertThat(RepoInspectionHelper.detectForbiddenGplArtifacts(jars.map { it.absolutePath })).isEmpty()
        assertThat(RepoInspectionHelper.inspectJarLicenseContents(jars)).isEmpty()
    }

    @Test
    fun t1_f17_06_mobileAndWearManifestsShareApplicationIdAndDeclareWatchCapability() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val mobileMerged = File(
            repoRoot,
            "WearDoCompanion/app/build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml",
        )
        val wearMerged = File(
            repoRoot,
            "WearDoWatch/app/build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml",
        )
        assertThat(mobileMerged.isFile).isTrue()
        assertThat(wearMerged.isFile).isTrue()

        val mobileRoot = parseXmlRoot(mobileMerged)
        val wearRoot = parseXmlRoot(wearMerged)
        assertThat(mobileRoot.getAttribute("package")).isEqualTo("org.aralozkaya.weardo")
        assertThat(wearRoot.getAttribute("package")).isEqualTo("org.aralozkaya.weardo")

        val wearXml = File(repoRoot, "WearDoWatch/app/src/main/res/values/wear.xml")
        assertThat(wearXml.isFile).isTrue()
        val wearXmlRoot = parseXmlRoot(wearXml)
        val arrays = wearXmlRoot.getElementsByTagName("string-array")
        val capabilityItems = mutableListOf<String>()
        for (i in 0 until arrays.length) {
            val arr = arrays.item(i) as? Element ?: continue
            if (arr.getAttribute("name") == "android_wear_capabilities") {
                val items = arr.getElementsByTagName("item")
                for (j in 0 until items.length) {
                    capabilityItems += items.item(j).textContent.trim()
                }
            }
        }
        assertThat(capabilityItems).contains(WearDataLayerContract.CAPABILITY_WATCH_INSTALLED)
    }

    @Test
    fun t2_f17_01_gplDetectorCatchesSyntheticCopyleftAndRealRepoHasZero() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val catalog = RepoInspectionHelper.parseVersionCatalog(
            File(repoRoot, "gradle/libs.versions.toml").readText(Charsets.UTF_8),
        )
        assertThat(
            RepoInspectionHelper.detectForbiddenGplArtifacts(catalog.libraries.map { it.coordinate }),
        ).isEmpty()
        assertThat(
            RepoInspectionHelper.detectForbiddenGplArtifacts(RepoInspectionHelper.scanClasspathJars()),
        ).isEmpty()

        val caught = RepoInspectionHelper.detectForbiddenGplArtifacts(
            listOf("com.github.bitfireAT:dav4jvm:2.2", "at.bitfire:ical4android:1.0"),
        )
        assertThat(caught).hasSize(2)
    }

    @Test
    fun t2_f17_02_thirdPartyNoticesCoversEveryCatalogLibraryWithMatchingSpdx() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val catalog = RepoInspectionHelper.parseVersionCatalog(
            File(repoRoot, "gradle/libs.versions.toml").readText(Charsets.UTF_8),
        )
        val notices = RepoInspectionHelper.parseThirdPartyNotices(
            File(repoRoot, "docs/THIRD_PARTY_NOTICES.md").readText(Charsets.UTF_8),
        )

        assertThat(RepoInspectionHelper.validateNoticesAgainstCatalog(catalog, notices)).isEmpty()
        assertThat(notices.filter { it.license !in RepoInspectionHelper.ALLOWED_NOTICE_LICENSES }).isEmpty()
    }

    @Test
    fun t2_f17_06_mobilePackagingHasNoLegacyWearAppEmbedding() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val mobileBuild = File(repoRoot, "WearDoCompanion/app/build.gradle.kts").readText(Charsets.UTF_8)
        assertThat(mobileBuild).doesNotContain("wearApp")

        val mobileMerged = File(
            repoRoot,
            "WearDoCompanion/app/build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml",
        )
        assertThat(mobileMerged.isFile).isTrue()
        val manifestText = mobileMerged.readText(Charsets.UTF_8)
        assertThat(manifestText).doesNotContain("com.google.android.wearable.beta.app")
    }

    @Test
    fun t3_01_agentsNoticesAndCatalogMutualAlignment() {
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
        assertThat(RepoInspectionHelper.validateNoticesAgainstCatalog(catalog, notices)).isEmpty()
    }

    @Test
    fun t3_03_watchInstallUriMatchesWearApplicationIdAndCapabilityContract() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val settings = RepoInspectionHelper.parseSettingsModules(repoRoot)
        val mobileAppId = RepoInspectionHelper.readApplicationId(
            File(settings.modules.getValue(":mobile").projectDir, "build.gradle.kts"),
        )
        val wearAppId = RepoInspectionHelper.readApplicationId(
            File(settings.modules.getValue(":wear").projectDir, "build.gradle.kts"),
        )
        assertThat(mobileAppId).isEqualTo("org.aralozkaya.weardo")
        assertThat(wearAppId).isEqualTo("org.aralozkaya.weardo")

        val wearMerged = File(
            repoRoot,
            "WearDoWatch/app/build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml",
        )
        val wearRoot = parseXmlRoot(wearMerged)
        val packageId = wearRoot.getAttribute("package")
        assertThat("market://details?id=$packageId").isEqualTo("market://details?id=org.aralozkaya.weardo")

        val wearXmlText = File(repoRoot, "WearDoWatch/app/src/main/res/values/wear.xml").readText(Charsets.UTF_8)
        assertThat(wearXmlText).contains(WearDataLayerContract.CAPABILITY_WATCH_INSTALLED)
    }
}
