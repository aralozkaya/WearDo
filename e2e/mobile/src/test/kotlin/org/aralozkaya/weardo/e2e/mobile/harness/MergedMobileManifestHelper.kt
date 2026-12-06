package org.aralozkaya.weardo.e2e.mobile.harness

import org.aralozkaya.weardo.e2e.harness.RepoInspectionHelper
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException

/**
 * Parses `:mobile` merged debug manifest artifact produced by `:mobile:processDebugManifest`.
 */
object MergedMobileManifestHelper {

    private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"

    data class ParsedMobileManifest(
        val manifestFile: File,
        val rawXml: String,
        val packageName: String,
        val usesPermissions: Set<String>,
        val queriesProviders: Set<String>,
        val queriesPackages: Set<String>,
        val receivers: List<String>,
        val activities: List<String>,
        val metaDataNames: Set<String>,
    )

    fun resolveMergedManifestFile(repoRoot: File = RepoInspectionHelper.findRepoRoot()): File {
        val merged = File(
            repoRoot,
            "WearDoCompanion/app/build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml",
        )
        require(merged.isFile) {
            "Expected merged :mobile manifest at ${merged.absolutePath}. Ensure :mobile:processDebugManifest ran."
        }
        return merged
    }

    fun parseMergedManifest(repoRoot: File = RepoInspectionHelper.findRepoRoot()): ParsedMobileManifest {
        val manifestFile = resolveMergedManifestFile(repoRoot)
        val rawXml = manifestFile.readText(Charsets.UTF_8)
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isXIncludeAware = false
            isExpandEntityReferences = false
            try {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            } catch (_: ParserConfigurationException) {
            }
        }
        val doc = factory.newDocumentBuilder().parse(manifestFile)
        val root = doc.documentElement

        val permissions = linkedSetOf<String>()
        val usesPerms = root.getElementsByTagName("uses-permission")
        for (i in 0 until usesPerms.length) {
            val el = usesPerms.item(i) as? Element ?: continue
            val name = el.getAttributeNS(ANDROID_NS, "name").ifBlank { el.getAttribute("android:name") }
            if (name.isNotBlank()) permissions += name
        }

        val queryProviders = linkedSetOf<String>()
        val queryPackages = linkedSetOf<String>()
        val queriesNodes = root.getElementsByTagName("queries")
        for (i in 0 until queriesNodes.length) {
            val qEl = queriesNodes.item(i) as? Element ?: continue
            val providers = qEl.getElementsByTagName("provider")
            for (j in 0 until providers.length) {
                val pEl = providers.item(j) as? Element ?: continue
                val auth = pEl.getAttributeNS(ANDROID_NS, "authorities").ifBlank { pEl.getAttribute("android:authorities") }
                if (auth.isNotBlank()) queryProviders += auth
            }
            val pkgs = qEl.getElementsByTagName("package")
            for (j in 0 until pkgs.length) {
                val pkgEl = pkgs.item(j) as? Element ?: continue
                val name = pkgEl.getAttributeNS(ANDROID_NS, "name").ifBlank { pkgEl.getAttribute("android:name") }
                if (name.isNotBlank()) queryPackages += name
            }
        }

        val receivers = mutableListOf<String>()
        val receiverNodes = root.getElementsByTagName("receiver")
        for (i in 0 until receiverNodes.length) {
            val el = receiverNodes.item(i) as? Element ?: continue
            val name = el.getAttributeNS(ANDROID_NS, "name").ifBlank { el.getAttribute("android:name") }
            if (name.isNotBlank()) receivers += name
        }

        val activities = mutableListOf<String>()
        val activityNodes = root.getElementsByTagName("activity")
        for (i in 0 until activityNodes.length) {
            val el = activityNodes.item(i) as? Element ?: continue
            val name = el.getAttributeNS(ANDROID_NS, "name").ifBlank { el.getAttribute("android:name") }
            if (name.isNotBlank()) activities += name
        }

        val metaNames = linkedSetOf<String>()
        val metaNodes = root.getElementsByTagName("meta-data")
        for (i in 0 until metaNodes.length) {
            val el = metaNodes.item(i) as? Element ?: continue
            val name = el.getAttributeNS(ANDROID_NS, "name").ifBlank { el.getAttribute("android:name") }
            if (name.isNotBlank()) metaNames += name
        }

        return ParsedMobileManifest(
            manifestFile = manifestFile,
            rawXml = rawXml,
            packageName = root.getAttribute("package"),
            usesPermissions = permissions,
            queriesProviders = queryProviders,
            queriesPackages = queryPackages,
            receivers = receivers,
            activities = activities,
            metaDataNames = metaNames,
        )
    }
}
