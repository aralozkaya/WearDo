package org.aralozkaya.weardo.e2e.mobile.tests

import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Status
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.aralozkaya.weardo.e2e.harness.RepoInspectionHelper
import org.aralozkaya.weardo.e2e.mobile.harness.E2eMobileHostRule
import org.aralozkaya.weardo.e2e.mobile.harness.MergedMobileManifestHelper
import org.aralozkaya.weardo.shared.sync.WearDataLayerContract
import org.aralozkaya.weardocompanion.feature.ui.WearDoCompanionApp
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallCoordinator
import org.aralozkaya.weardocompanion.feature.watchinstall.WatchInstallState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException

/**
 * F11: `WearDoCompanion` Watch-Install Trigger & Packaging Reference
 * (`T1-F11-01..06`, `T2-F11-01..06`, `T3-18`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class F11WatchInstallAndPackagingTest {

    @get:Rule
    val host = E2eMobileHostRule()

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun t1_f11_01_pairedNodeMissingCapabilityFiresRemotePlayStoreIntent(): Unit = runBlocking {
        host.dataLayer.addNode("watch-1", "Pixel Watch", watchAppInstalled = false)

        val state = host.container.watchInstallCoordinator.checkAndPromptIfNeeded(forcePrompt = true)
        assertThat(state).isInstanceOf(WatchInstallState.PromptTriggered::class.java)
        assertThat(host.dataLayer.remoteInstallAttempts).hasSize(1)

        val attempt = host.dataLayer.remoteInstallAttempts.single()
        assertThat(attempt.targetNodeId).isEqualTo("watch-1")
        assertThat(attempt.intent.action).isEqualTo(Intent.ACTION_VIEW)
        assertThat(attempt.intent.categories).contains(Intent.CATEGORY_BROWSABLE)
        assertThat(attempt.intent.dataString).isEqualTo("market://details?id=org.aralozkaya.weardo")
    }

    @Test
    fun t1_f11_02_pairedNodeWithCapabilityDoesNotFireRemoteInstallPrompt(): Unit = runBlocking {
        host.dataLayer.addNode("watch-1", "Pixel Watch", watchAppInstalled = true)

        val state = host.container.watchInstallCoordinator.checkAndPromptIfNeeded(forcePrompt = false)
        assertThat(state).isInstanceOf(WatchInstallState.AlreadyInstalled::class.java)
        assertThat(host.dataLayer.remoteInstallAttempts).isEmpty()
    }

    @Test
    fun t1_f11_03_wearXmlDeclaresWatchInstalledCapability() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val wearXml = File(repoRoot, "WearDoWatch/app/src/main/res/values/wear.xml")
        assertThat(wearXml.isFile).isTrue()

        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isXIncludeAware = false
            isExpandEntityReferences = false
            try {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            } catch (_: ParserConfigurationException) {
            }
        }
        val doc = factory.newDocumentBuilder().parse(wearXml)
        val items = doc.getElementsByTagName("item")
        val values = (0 until items.length).map { (items.item(it) as Element).textContent.trim() }
        assertThat(values).contains(WearDataLayerContract.CAPABILITY_WATCH_INSTALLED)
    }

    @Test
    fun t1_f11_04_mobileAndWearApplicationIdsMatchMarketUri() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val mobileMerged = MergedMobileManifestHelper.parseMergedManifest(repoRoot)
        val wearMerged = File(
            repoRoot,
            "WearDoWatch/app/build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml",
        )
        assertThat(wearMerged.isFile).isTrue()
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(wearMerged)
        val wearPackage = doc.documentElement.getAttribute("package")

        assertThat(mobileMerged.packageName).isEqualTo("org.aralozkaya.weardo")
        assertThat(wearPackage).isEqualTo("org.aralozkaya.weardo")
    }

    @Test
    fun t1_f11_05_automaticCheckLeavesInstallNoticeHidden() {
        val notice = WatchInstallCoordinator.SILENT_INSTALL_RESTRICTION_NOTICE
        assertThat(notice.lowercase()).contains("silent")
        assertThat(notice.lowercase()).contains("prohibit")
        assertThat(notice.lowercase()).contains("confirm")

        host.dataLayer.addNode("watch-1", "Pixel Watch", watchAppInstalled = false)
        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = true)
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            host.watchInstallCapabilityChecks.get() >= 1 &&
                host.watchInstallPingChecks.get() >= 1 &&
                host.container.watchInstallCoordinator.state.value !is WatchInstallState.Checking
        }
        composeRule.waitForIdle()
        assertThat(host.dataLayer.remoteInstallAttempts).isEmpty()
        assertThat(composeRule.onAllNodesWithTag(WearDoTestTags.WATCH_INSTALL_NOTICE).fetchSemanticsNodes()).isEmpty()
    }

    @Test
    fun t1_f11_06_multiNodePromptsOnlyMissingWatchLeavingInstalledUntouched(): Unit = runBlocking {
        host.dataLayer.addNode("node-A", "Watch A", watchAppInstalled = true)
        host.dataLayer.addNode("node-B", "Watch B", watchAppInstalled = false)

        val state = host.container.watchInstallCoordinator.checkAndPromptIfNeeded(forcePrompt = true)
        assertThat(state).isInstanceOf(WatchInstallState.PromptTriggered::class.java)
        val triggered = state as WatchInstallState.PromptTriggered
        assertThat(triggered.targetNodes.map { it.id }).containsExactly("node-B")
        assertThat(host.dataLayer.remoteInstallAttempts.map { it.targetNodeId }).containsExactly("node-B")
    }

    @Test
    fun t2_f11_01_zeroPairedNodesReportsNoWatchConnectedWithoutRemotePrompt(): Unit = runBlocking {
        host.dataLayer.reset()
        val state = host.container.watchInstallCoordinator.checkAndPromptIfNeeded(forcePrompt = false)
        assertThat(state).isEqualTo(WatchInstallState.NoWatchConnected)
        assertThat(host.dataLayer.remoteInstallAttempts).isEmpty()
    }

    @Test
    fun t2_f11_02_remoteIntentExceptionSurfacesPromptFailedWithGuidanceWithoutCrash(): Unit = runBlocking {
        host.dataLayer.addNode("watch-no-play", "Watch No Play", watchAppInstalled = false)
        host.dataLayer.remoteIntentExceptionMessage = "Play Store unavailable on paired watch"

        val state = host.container.watchInstallCoordinator.checkAndPromptIfNeeded(forcePrompt = true)
        assertThat(state).isInstanceOf(WatchInstallState.PromptFailed::class.java)
        val failed = state as WatchInstallState.PromptFailed
        assertThat(failed.errorMessage).contains("Play Store unavailable")
        assertThat(failed.restrictionNotice).isEqualTo(WatchInstallCoordinator.SILENT_INSTALL_RESTRICTION_NOTICE)
    }

    @Test
    fun t2_f11_03_capabilityClientApiExceptionHandledGracefullyWithoutCrashingUi() {
        host.dataLayer.addNode("watch-1", "Pixel Watch", watchAppInstalled = false)
        host.dataLayer.capabilityClientException = ApiException(Status.RESULT_INTERNAL_ERROR)

        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = true)
        }
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_SCREEN).assertIsDisplayed()

        val state = runBlocking {
            host.container.watchInstallCoordinator.checkAndPromptIfNeeded(forcePrompt = true)
        }
        assertThat(state).isNotEqualTo(WatchInstallState.Checking)

        composeRule.waitUntil(5_000) {
            host.container.watchInstallCoordinator.state.value !is WatchInstallState.Checking
        }
        composeRule.onNodeWithTag(WearDoTestTags.TASK_LIST_SCREEN).assertIsDisplayed()
    }

    @Test
    fun t2_f11_04_midSessionWatchInstallHaltsRepeatPrompts(): Unit = runBlocking {
        host.dataLayer.addNode("watch-1", "Pixel Watch", watchAppInstalled = false)
        val initial = host.container.watchInstallCoordinator.checkAndPromptIfNeeded(forcePrompt = true)
        assertThat(initial).isInstanceOf(WatchInstallState.PromptTriggered::class.java)
        assertThat(host.dataLayer.remoteInstallAttempts).hasSize(1)

        // Watch completes Play Store install mid-session
        host.dataLayer.setWatchInstalled("watch-1", true)
        val afterInstall = host.container.watchInstallCoordinator.checkAndPromptIfNeeded(forcePrompt = false)
        assertThat(afterInstall).isInstanceOf(WatchInstallState.AlreadyInstalled::class.java)
        assertThat(host.dataLayer.remoteInstallAttempts).hasSize(1)
    }

    @Test
    fun t2_f11_05_remoteIntentContainsBrowsableCategoryAndMarketUri(): Unit = runBlocking {
        host.dataLayer.addNode("watch-1", "Pixel Watch", watchAppInstalled = false)
        host.container.watchInstallCoordinator.checkAndPromptIfNeeded(forcePrompt = true)

        val intent = host.dataLayer.remoteInstallAttempts.single().intent
        assertThat(intent.categories).contains(Intent.CATEGORY_BROWSABLE)
        val uri = intent.dataString!!
        assertThat(uri.startsWith("market://") || uri.startsWith("https://play.google.com/")).isTrue()
    }

    @Test
    fun t2_f11_06_repeatedAutoChecksInSameSessionDeduplicateRemotePrompts(): Unit = runBlocking {
        host.dataLayer.addNode("watch-1", "Pixel Watch", watchAppInstalled = false)
        host.container.watchInstallCoordinator.checkAndPromptIfNeeded(forcePrompt = false)
        host.container.watchInstallCoordinator.checkAndPromptIfNeeded(forcePrompt = false)

        assertThat(host.dataLayer.remoteInstallAttempts).isEmpty()
    }

    @Test
    fun t3_18_companionBannerShowsNoticeAndUiActionFiresRemoteMarketIntent() {
        host.dataLayer.addNode("watch-1", "Pixel Watch", watchAppInstalled = false)

        composeRule.setContent {
            WearDoCompanionApp(container = host.container, autoCheckWatchInstallOnStart = false)
        }
        runBlocking { host.container.watchInstallCoordinator.checkAndPromptIfNeeded(forcePrompt = true) }

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(WearDoTestTags.WATCH_INSTALL_CARD).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(WearDoTestTags.WATCH_INSTALL_CARD).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.WATCH_INSTALL_NOTICE).assertIsDisplayed()

        val countBefore = host.dataLayer.remoteInstallAttempts.size
        composeRule.onNodeWithTag(WearDoTestTags.BTN_CHECK_WATCH_INSTALL).performClick()

        composeRule.waitUntil(5_000) {
            host.dataLayer.remoteInstallAttempts.size > countBefore
        }
        assertThat(host.dataLayer.remoteInstallAttempts.last().intent.dataString)
            .isEqualTo("market://details?id=org.aralozkaya.weardo")
    }
}
