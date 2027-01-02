package org.aralozkaya.weardo.e2e.tests

import com.google.common.truth.Truth.assertThat
import org.aralozkaya.weardo.e2e.harness.RepoInspectionHelper
import org.aralozkaya.weardo.shared.caldav.CalDavClient
import org.aralozkaya.weardo.shared.caldav.IcsCodec
import org.aralozkaya.weardo.shared.data.repository.RoomTaskRepository
import org.aralozkaya.weardo.shared.model.TodoTask
import org.aralozkaya.weardo.shared.sync.WearDataLayerContract
import org.junit.Test
import java.io.File
import java.util.Properties

/**
 * F3: Unified Multi-Module Gradle Build Contract (T1-F3-01..06, T2-F3-01..06).
 */
class F3GradleBuildContractTest {

    @Test
    fun t1_f3_01_settingsGradleIncludesAllUnifiedModules() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val parsed = RepoInspectionHelper.parseSettingsModules(repoRoot)

        assertThat(parsed.rootProjectName).isEqualTo("WearDo")
        assertThat(parsed.includedPaths).containsAtLeast(
            ":shared:model",
            ":shared:caldav",
            ":shared:data",
            ":shared:sync",
            ":mobile",
            ":wear",
            ":e2e",
            ":e2e:core",
            ":e2e:mobile",
            ":e2e:wear",
            ":e2e:crossapp",
        )
        assertThat(parsed.modules.getValue(":mobile").projectDir.canonicalPath)
            .isEqualTo(File(repoRoot, "WearDoCompanion/app").canonicalPath)
        assertThat(parsed.modules.getValue(":wear").projectDir.canonicalPath)
            .isEqualTo(File(repoRoot, "WearDoWatch/app").canonicalPath)
    }

    @Test
    fun t1_f3_02_toolchainVersionsAndSdkLevelsMatchProjectContract() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val catalog = RepoInspectionHelper.parseVersionCatalog(
            File(repoRoot, "gradle/libs.versions.toml").readText(Charsets.UTF_8),
        )
        assertThat(catalog.versions["agp"]).isEqualTo("9.5.3")

        val wrapperProps = File(repoRoot, "gradle/wrapper/gradle-wrapper.properties").readText(Charsets.UTF_8)
        assertThat(wrapperProps).contains("gradle-9.6.0-bin.zip")

        val daemonProps = Properties().apply {
            File(repoRoot, "gradle/gradle-daemon-jvm.properties").inputStream().use(::load)
        }
        assertThat(daemonProps.getProperty("toolchainVersion")).isEqualTo("25")

        val settings = RepoInspectionHelper.parseSettingsModules(repoRoot)
        val androidModules = RepoInspectionHelper.findAndroidModules(settings)
        val appModules = RepoInspectionHelper.findAndroidApplicationModules(settings)
        assertThat(androidModules.map { it.gradlePath }).containsAtLeast(
            ":shared:data",
            ":shared:sync",
            ":mobile",
            ":mobile:feature",
            ":wear",
            ":wear:feature",
            ":e2e:core",
            ":e2e:mobile",
            ":e2e:wear",
            ":e2e:crossapp",
        )
        assertThat(androidModules.map { it.gradlePath }).doesNotContain(":e2e")
        assertThat(appModules.map { it.gradlePath }).containsExactly(":mobile", ":wear")

        for (androidModule in androidModules) {
            val buildText = File(androidModule.projectDir, "build.gradle.kts")
                .readText(Charsets.UTF_8)
            assertThat(buildText).contains("compileSdk = 37")
            assertThat(buildText).contains("minSdk = 31")
        }
        for (appModule in appModules) {
            val buildText = File(appModule.projectDir, "build.gradle.kts")
                .readText(Charsets.UTF_8)
            assertThat(buildText).contains("targetSdk = 37")
        }
    }

    @Test
    fun t1_f3_03_agp9BuiltInKotlinComposeCompilerAndKspUsedProperly() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val settings = RepoInspectionHelper.parseSettingsModules(repoRoot)

        for (modulePath in settings.includedPaths) {
            val buildText = File(settings.modules.getValue(modulePath).projectDir, "build.gradle.kts")
                .readText(Charsets.UTF_8)
            assertThat(buildText).doesNotContain("org.jetbrains.kotlin.android")
            assertThat(buildText).doesNotContain("libs.plugins.kotlin.android")
        }

        val composeModules = settings.includedPaths.filter { path ->
            path == ":mobile" || path.startsWith(":mobile:") ||
                path == ":wear" || path.startsWith(":wear:") ||
                path.startsWith(":e2e:") ||
                File(settings.modules.getValue(path).projectDir, "build.gradle.kts")
                    .readText(Charsets.UTF_8).contains("compose")
        }
        assertThat(composeModules).containsAtLeast(
            ":mobile",
            ":mobile:feature",
            ":wear",
            ":wear:feature",
            ":e2e:core",
            ":e2e:mobile",
            ":e2e:wear",
            ":e2e:crossapp",
        )
        for (composeModule in composeModules) {
            val buildText = File(settings.modules.getValue(composeModule).projectDir, "build.gradle.kts")
                .readText(Charsets.UTF_8)
            assertThat(buildText).contains("libs.plugins.kotlin.compose")
            assertThat(buildText).contains("compose = true")
        }

        val dataBuild = File(settings.modules.getValue(":shared:data").projectDir, "build.gradle.kts")
            .readText(Charsets.UTF_8)
        assertThat(dataBuild).contains("libs.plugins.ksp")
        assertThat(dataBuild).contains("room.schemaLocation")
    }

    @Test
    fun t1_f3_04_mobileAndWearDeclareAlignedApplicationId() {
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
        assertThat(
            RepoInspectionHelper.validateApplicationIds(
                mapOf(":mobile" to mobileAppId, ":wear" to wearAppId),
            ),
        ).isEmpty()
    }

    @Test
    fun t1_f3_05_sharedModulesResolveOnClasspathAndAlignOnJvm17() {
        // Note: Gradle executing `:e2e:testDebugUnitTest` is the outer compilation gate;
        // do NOT invoke `./gradlew` recursively inside a unit test.
        assertThat(TodoTask::class.java.name).isNotEmpty()
        assertThat(IcsCodec::class.java.name).isNotEmpty()
        assertThat(CalDavClient::class.java.name).isNotEmpty()
        assertThat(RoomTaskRepository::class.java.name).isNotEmpty()
        assertThat(WearDataLayerContract.CAPABILITY_WATCH_INSTALLED).isEqualTo("wear_do_watch_installed")

        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val settings = RepoInspectionHelper.parseSettingsModules(repoRoot)
        for (modulePath in settings.includedPaths) {
            if (modulePath == ":e2e") continue
            val buildText = File(settings.modules.getValue(modulePath).projectDir, "build.gradle.kts")
                .readText(Charsets.UTF_8)
            assertThat(buildText).contains("VERSION_17")
            assertThat(buildText).contains("JVM_17")
        }
    }

    @Test
    fun t1_f3_06_gradlePropertiesEnablesUtf8AndAndroidX() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val props = Properties().apply {
            File(repoRoot, "gradle.properties").inputStream().use(::load)
        }
        assertThat(props.getProperty("org.gradle.jvmargs")).contains("-Dfile.encoding=UTF-8")
        assertThat(props.getProperty("android.useAndroidX")).isEqualTo("true")
    }

    @Test
    fun t2_f3_01_zeroBannedAgp8DslAcrossAllBuildScripts() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val settings = RepoInspectionHelper.parseSettingsModules(repoRoot)
        val bannedPatterns = listOf(
            "org.jetbrains.kotlin.android",
            "org.jetbrains.kotlin.kapt",
            "kotlin(\"android\")",
            "kotlin(\"kapt\")",
            "wearApp(",
            "composeOptions",
        )

        for (modulePath in settings.includedPaths) {
            val buildText = File(settings.modules.getValue(modulePath).projectDir, "build.gradle.kts")
                .readText(Charsets.UTF_8)
            for (banned in bannedPatterns) {
                assertThat(buildText).doesNotContain(banned)
            }
        }
    }

    @Test
    fun t2_f3_02_noConflictingNestedSettingsGradleInMobileOrWearDirs() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val settings = RepoInspectionHelper.parseSettingsModules(repoRoot)
        val candidateDirs = linkedSetOf(
            File(repoRoot, "WearDoCompanion"),
            File(repoRoot, "WearDoWatch"),
            File(repoRoot, "shared"),
            File(repoRoot, "e2e"),
        )
        settings.modules.values.forEach { module ->
            candidateDirs += module.projectDir
            module.projectDir.parentFile?.takeIf { it.canonicalFile != repoRoot.canonicalFile }?.let {
                candidateDirs += it
            }
        }
        for (dir in candidateDirs) {
            assertThat(File(dir, "settings.gradle.kts").exists()).isFalse()
            assertThat(File(dir, "settings.gradle").exists()).isFalse()
        }
    }

    @Test
    fun t2_f3_03_androidModulesEnforceSdkBounds() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val settings = RepoInspectionHelper.parseSettingsModules(repoRoot)

        val minSdkRegex = Regex("""minSdk\s*=\s*(\d+)""")
        val compileSdkRegex = Regex("""compileSdk\s*=\s*(\d+)""")
        val targetSdkRegex = Regex("""targetSdk\s*=\s*(\d+)""")

        val androidModules = RepoInspectionHelper.findAndroidModules(settings)
        val appPaths = RepoInspectionHelper.findAndroidApplicationModules(settings).map { it.gradlePath }.toSet()
        assertThat(androidModules.map { it.gradlePath }).containsAtLeast(
            ":shared:data",
            ":shared:sync",
            ":mobile",
            ":mobile:feature",
            ":wear",
            ":wear:feature",
            ":e2e:core",
            ":e2e:mobile",
            ":e2e:wear",
            ":e2e:crossapp",
        )
        assertThat(androidModules.map { it.gradlePath }).doesNotContain(":e2e")

        for (androidModule in androidModules) {
            val text = File(androidModule.projectDir, "build.gradle.kts")
                .readText(Charsets.UTF_8)
            val minSdk = minSdkRegex.find(text)?.groupValues?.get(1)?.toInt()
            val compileSdk = compileSdkRegex.find(text)?.groupValues?.get(1)?.toInt()
            assertThat(minSdk).isAtLeast(31)
            assertThat(compileSdk).isEqualTo(37)
            if (androidModule.gradlePath in appPaths) {
                val targetSdk = targetSdkRegex.find(text)?.groupValues?.get(1)?.toInt()
                assertThat(targetSdk).isEqualTo(37)
            }
        }
    }

    @Test
    fun t2_f3_04_divergentApplicationIdsFailValidatorLoudly() {
        val errors = RepoInspectionHelper.validateApplicationIds(
            mapOf(
                ":mobile" to "org.aralozkaya.weardo.phone",
                ":wear" to "org.aralozkaya.weardo.watch",
            ),
        )
        assertThat(errors).isNotEmpty()
        assertThat(errors.first()).contains("Mismatched applicationId")
    }

    @Test
    fun t2_f3_05_roomUsesKspAndNeverKapt() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val settings = RepoInspectionHelper.parseSettingsModules(repoRoot)

        val dataBuild = File(settings.modules.getValue(":shared:data").projectDir, "build.gradle.kts")
            .readText(Charsets.UTF_8)
        assertThat(dataBuild).contains("ksp(libs.androidx.room.compiler)")
        assertThat(dataBuild).doesNotContain("kapt")

        val rootBuild = File(repoRoot, "build.gradle.kts").readText(Charsets.UTF_8)
        assertThat(rootBuild).contains("libs.plugins.ksp")
        assertThat(rootBuild).doesNotContain("kapt")
    }

    @Test
    fun t2_f3_06_localPropertiesOrEnvResolvesAndroidSdkUnderJbr25() {
        val repoRoot = RepoInspectionHelper.findRepoRoot()
        val localPropsFile = File(repoRoot, "local.properties")
        val propSdkDir = if (localPropsFile.isFile) {
            val props = Properties().apply { localPropsFile.inputStream().use(::load) }
            props.getProperty("sdk.dir")?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        val sdkDirPath = propSdkDir
            ?: System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }
            ?: System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }

        assertThat(sdkDirPath).isNotNull()
        assertThat(File(sdkDirPath!!).isDirectory).isTrue()
    }
}
