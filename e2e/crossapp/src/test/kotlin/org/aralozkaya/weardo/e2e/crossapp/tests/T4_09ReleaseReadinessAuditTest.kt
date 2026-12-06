package org.aralozkaya.weardo.e2e.crossapp.tests

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.MaterialTheme as WearMaterialTheme
import androidx.wear.compose.material3.MotionScheme as WearMotionScheme
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.aralozkaya.weardo.e2e.crossapp.harness.CrossAppTestHarness
import org.aralozkaya.weardo.e2e.harness.RepoInspectionHelper
import org.aralozkaya.weardo.e2e.harness.VTodoFixtureFactory
import org.aralozkaya.weardo.feature.ui.WearDoWatchApp
import org.aralozkaya.weardo.feature.ui.WearDoWatchTestTags
import org.aralozkaya.weardo.feature.ui.theme.WearDoWatchTheme
import org.aralozkaya.weardo.shared.caldav.IcsCodec
import org.aralozkaya.weardocompanion.feature.ui.WearDoCompanionApp
import org.aralozkaya.weardocompanion.feature.ui.WearDoTestTags
import org.aralozkaya.weardocompanion.feature.ui.theme.WearDoTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * `T4-09`: Release-Readiness Audit verifying persistent rules (`AGENTS.md`), license compliance
 * (`docs/THIRD_PARTY_NOTICES.md`, zero GPLv3), aligned `applicationId`, shared `IcsCodec`/model
 * parity, and Material 3 Expressive rubric across both Phone and Watch.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class T4_09ReleaseReadinessAuditTest {

    @get:Rule
    val harness = CrossAppTestHarness()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    @Test
    fun t4_09_releaseReadinessAuditRulesLicensesAppIdParityAndM3eRubric() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()

        // 1. Persistent coding rules (AGENTS.md)
        val agentsText = RepoInspectionHelper.requireAgentsMd(repoRoot)
        assertThat(agentsText).contains("Material 3 Expressive")
        assertThat(agentsText).contains(":shared:model")
        assertThat(agentsText).contains("JAVA_HOME")

        // 2. License compliance & attribution ledger
        val catalogText = File(repoRoot, "gradle/libs.versions.toml").readText(Charsets.UTF_8)
        val noticesText = File(repoRoot, "docs/THIRD_PARTY_NOTICES.md").readText(Charsets.UTF_8)
        val catalog = RepoInspectionHelper.parseVersionCatalog(catalogText)
        val notices = RepoInspectionHelper.parseThirdPartyNotices(noticesText)

        assertThat(RepoInspectionHelper.validateNoticesAgainstCatalog(catalog, notices)).isEmpty()
        val declaredCoords = catalog.libraries.map { "${it.group}:${it.name}" }
        assertThat(RepoInspectionHelper.detectForbiddenGplArtifacts(declaredCoords)).isEmpty()
        assertThat(RepoInspectionHelper.detectForbiddenGplArtifacts(RepoInspectionHelper.scanClasspathJars())).isEmpty()

        // 3. Aligned applicationId across :mobile and :wear
        val settings = RepoInspectionHelper.parseSettingsModules(repoRoot)
        val appIds = RepoInspectionHelper.findAndroidApplicationModules(settings)
            .associate { it.gradlePath to RepoInspectionHelper.readApplicationId(File(it.projectDir, "build.gradle.kts")) }
        assertThat(RepoInspectionHelper.validateApplicationIds(appIds)).isEmpty()
        assertThat(appIds.values.distinct()).containsExactly("org.aralozkaya.weardo")

        // 4. Shared IcsCodec / TodoTask parity
        val seed = VTodoFixtureFactory.fullTask(uid = "audit-parity-1", parentUid = null)
        val roundTripped = IcsCodec.parseTasks(IcsCodec.exportTasks(listOf(seed))).single()
        assertThat(roundTripped.summary).isEqualTo(seed.summary)
        assertThat(roundTripped.extraProperties).isEqualTo(seed.extraProperties)
        assertThat(roundTripped.reminders).hasSize(seed.reminders.size)

        // 5. Phone M3 Expressive rubric (MotionScheme.expressive(), chrome, >=48dp touch targets)
        var phoneMotion: MotionScheme? = null
        harness.renderPhoneUi(composeRule) {
            WearDoTheme {
                phoneMotion = MaterialTheme.motionScheme
                WearDoCompanionApp(container = harness.phoneContainer, autoCheckWatchInstallOnStart = false)
            }
        }
        assertThat(phoneMotion).isEqualTo(MotionScheme.expressive())
        composeRule.onNodeWithTag(WearDoTestTags.SEARCH_BAR).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.FAB_CREATE_TASK).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoTestTags.BTN_SORT_MENU).assertIsDisplayed()
        for (tag in listOf(
            WearDoTestTags.FAB_CREATE_TASK,
            WearDoTestTags.SEARCH_BAR,
            WearDoTestTags.BTN_OPEN_SETUP,
            WearDoTestTags.BTN_OPEN_SETTINGS,
        )) {
            val touch = composeRule.onNodeWithTag(tag).fetchSemanticsNode().touchBoundsInRoot
            assertWithMessage("Phone $tag touch height")
                .that((touch.height / composeRule.density.density).dp).isAtLeast(48.dp)
        }

        // 6. Watch Wear M3 Expressive rubric (MotionScheme.expressive(), scaffolding, bottom EdgeButton, >=48dp)
        var watchMotion: WearMotionScheme? = null
        harness.renderWatchUi(composeRule) {
            WearDoWatchTheme {
                watchMotion = WearMaterialTheme.motionScheme
            }
        }
        assertThat(watchMotion).isNotNull()
        assertThat(watchMotion!!::class.java).isEqualTo(WearMotionScheme.expressive()::class.java)

        harness.renderWatchUi(composeRule) {
            WearDoWatchApp(container = harness.watchContainer)
        }
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST)
            .performScrollToNode(hasTestTag(WearDoWatchTestTags.WATCH_SYNC_STATUS_CHIP))
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_TASK_LIST).performTouchInput {
            swipeUp(startY = centerY + 40f, endY = centerY - 60f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).assertIsDisplayed()
        val edgeBounds = composeRule.onNodeWithTag(WearDoWatchTestTags.WATCH_ADD_EDGE_BUTTON).getUnclippedBoundsInRoot()
        assertThat(edgeBounds.bottom - edgeBounds.top).isAtLeast(48.dp)
    }
}
