package org.aralozkaya.weardo.e2e.wear.harness

import androidx.wear.watchface.complications.data.ComplicationType
import org.aralozkaya.weardo.e2e.harness.RepoInspectionHelper
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException

/**
 * Parses `:wear` merged debug manifest artifact produced by `:wear:processDebugManifest`
 * along with `WearDoWatch/app/src/main/res/values/wear.xml`.
 */
object MergedWearManifestHelper {

    private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"

    data class DeclaredService(
        val name: String,
        val permission: String?,
        val exported: String?,
        val intentActions: Set<String>,
        val metaData: Map<String, String>,
    ) {
        val supportedComplicationTypes: Set<ComplicationType>
            get() {
                val raw = metaData["android.support.wearable.complications.SUPPORTED_TYPES"].orEmpty()
                return raw.split(',')
                    .mapNotNull { token -> mapManifestTypeToken(token.trim()) }
                    .toSet()
            }

        val updatePeriodSeconds: Int?
            get() = metaData["android.support.wearable.complications.UPDATE_PERIOD_SECONDS"]?.toIntOrNull()
    }

    data class ParsedWearManifest(
        val manifestFile: File,
        val rawXml: String,
        val packageName: String,
        val usesFeatures: Set<String>,
        val usesPermissions: Set<String>,
        val applicationMetaData: Map<String, String>,
        val services: List<DeclaredService>,
        val tileServices: List<DeclaredService>,
        val complicationServices: List<DeclaredService>,
        val receivers: List<String>,
        val activities: List<String>,
        val wearCapabilities: List<String>,
    )

    fun mapManifestTypeToken(token: String): ComplicationType? = when (token.uppercase()) {
        "SHORT_TEXT" -> ComplicationType.SHORT_TEXT
        "LONG_TEXT" -> ComplicationType.LONG_TEXT
        "RANGED_VALUE" -> ComplicationType.RANGED_VALUE
        "ICON", "MONOCHROMATIC_IMAGE" -> ComplicationType.MONOCHROMATIC_IMAGE
        "SMALL_IMAGE" -> ComplicationType.SMALL_IMAGE
        "PHOTO_IMAGE" -> ComplicationType.PHOTO_IMAGE
        else -> null
    }

    fun resolveMergedManifestFile(repoRoot: File = RepoInspectionHelper.findRepoRoot()): File {
        val merged = File(
            repoRoot,
            "WearDoWatch/app/build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml",
        )
        require(merged.isFile) {
            "Expected merged :wear manifest at ${merged.absolutePath}. Ensure :wear:processDebugManifest ran."
        }
        return merged
    }

    fun parseWearCapabilities(repoRoot: File = RepoInspectionHelper.findRepoRoot()): List<String> {
        val wearXml = File(repoRoot, "WearDoWatch/app/src/main/res/values/wear.xml")
        require(wearXml.isFile) { "Missing wear.xml at ${wearXml.absolutePath}" }
        val doc = newHardenedDocumentBuilderFactory().newDocumentBuilder().parse(wearXml)
        val items = mutableListOf<String>()
        val arrays = doc.documentElement.getElementsByTagName("string-array")
        for (i in 0 until arrays.length) {
            val arrEl = arrays.item(i) as? Element ?: continue
            if (arrEl.getAttribute("name") == "android_wear_capabilities") {
                val itemNodes = arrEl.getElementsByTagName("item")
                for (j in 0 until itemNodes.length) {
                    val value = itemNodes.item(j).textContent?.trim().orEmpty()
                    if (value.isNotEmpty()) items += value
                }
            }
        }
        return items
    }

    fun parseMergedManifest(repoRoot: File = RepoInspectionHelper.findRepoRoot()): ParsedWearManifest {
        val manifestFile = resolveMergedManifestFile(repoRoot)
        val rawXml = manifestFile.readText(Charsets.UTF_8)
        val doc = newHardenedDocumentBuilderFactory().newDocumentBuilder().parse(manifestFile)
        val root = doc.documentElement

        val features = linkedSetOf<String>()
        val featureNodes = root.getElementsByTagName("uses-feature")
        for (i in 0 until featureNodes.length) {
            val el = featureNodes.item(i) as? Element ?: continue
            val name = androidAttr(el, "name")
            if (name.isNotBlank()) features += name
        }

        val permissions = linkedSetOf<String>()
        val permNodes = root.getElementsByTagName("uses-permission")
        for (i in 0 until permNodes.length) {
            val el = permNodes.item(i) as? Element ?: continue
            val name = androidAttr(el, "name")
            if (name.isNotBlank()) permissions += name
        }

        val appMeta = linkedMapOf<String, String>()
        val appEl = root.getElementsByTagName("application").item(0) as? Element
        if (appEl != null) {
            val childNodes = appEl.childNodes
            for (i in 0 until childNodes.length) {
                val child = childNodes.item(i) as? Element ?: continue
                if (child.tagName == "meta-data") {
                    val name = androidAttr(child, "name")
                    val value = androidAttr(child, "value").ifBlank { androidAttr(child, "resource") }
                    if (name.isNotBlank()) appMeta[name] = value
                }
            }
        }

        val services = mutableListOf<DeclaredService>()
        val serviceNodes = root.getElementsByTagName("service")
        for (i in 0 until serviceNodes.length) {
            val el = serviceNodes.item(i) as? Element ?: continue
            val name = androidAttr(el, "name")
            if (name.isBlank()) continue
            val actions = linkedSetOf<String>()
            val actionNodes = el.getElementsByTagName("action")
            for (j in 0 until actionNodes.length) {
                val actionEl = actionNodes.item(j) as? Element ?: continue
                val actionName = androidAttr(actionEl, "name")
                if (actionName.isNotBlank()) actions += actionName
            }
            val metaMap = linkedMapOf<String, String>()
            val metaNodes = el.getElementsByTagName("meta-data")
            for (j in 0 until metaNodes.length) {
                val metaEl = metaNodes.item(j) as? Element ?: continue
                val mName = androidAttr(metaEl, "name")
                val mVal = androidAttr(metaEl, "value").ifBlank { androidAttr(metaEl, "resource") }
                if (mName.isNotBlank()) metaMap[mName] = mVal
            }
            services += DeclaredService(
                name = name,
                permission = androidAttr(el, "permission").takeIf { it.isNotBlank() },
                exported = androidAttr(el, "exported").takeIf { it.isNotBlank() },
                intentActions = actions,
                metaData = metaMap,
            )
        }

        val receivers = mutableListOf<String>()
        val receiverNodes = root.getElementsByTagName("receiver")
        for (i in 0 until receiverNodes.length) {
            val el = receiverNodes.item(i) as? Element ?: continue
            val name = androidAttr(el, "name")
            if (name.isNotBlank()) receivers += name
        }

        val activities = mutableListOf<String>()
        val activityNodes = root.getElementsByTagName("activity")
        for (i in 0 until activityNodes.length) {
            val el = activityNodes.item(i) as? Element ?: continue
            val name = androidAttr(el, "name")
            if (name.isNotBlank()) activities += name
        }

        val tileServices = services.filter {
            it.permission == "com.google.android.wearable.permission.BIND_TILE_PROVIDER"
        }
        val complicationServices = services.filter {
            it.permission == "com.google.android.wearable.permission.BIND_COMPLICATION_PROVIDER"
        }

        return ParsedWearManifest(
            manifestFile = manifestFile,
            rawXml = rawXml,
            packageName = root.getAttribute("package"),
            usesFeatures = features,
            usesPermissions = permissions,
            applicationMetaData = appMeta,
            services = services,
            tileServices = tileServices,
            complicationServices = complicationServices,
            receivers = receivers,
            activities = activities,
            wearCapabilities = parseWearCapabilities(repoRoot),
        )
    }

    private fun androidAttr(el: Element, localName: String): String =
        el.getAttributeNS(ANDROID_NS, localName).ifBlank { el.getAttribute("android:$localName") }

    private fun newHardenedDocumentBuilderFactory(): DocumentBuilderFactory =
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isXIncludeAware = false
            isExpandEntityReferences = false
            try {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            } catch (_: ParserConfigurationException) {
            }
        }
}
