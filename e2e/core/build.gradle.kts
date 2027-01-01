plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "org.aralozkaya.weardo.e2e.core"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        minSdk = 31
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    val repoRootPath = rootProject.layout.projectDirectory.asFile.absolutePath

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all { test ->
                test.systemProperty("weardo.repoRoot", repoRootPath)
                test.jvmArgs(
                    "--add-opens=java.base/java.lang=ALL-UNNAMED",
                    "--add-opens=java.base/java.util=ALL-UNNAMED",
                    "--add-opens=java.base/java.io=ALL-UNNAMED",
                    "--add-opens=java.base/java.net=ALL-UNNAMED",
                    "--add-opens=java.base/java.security=ALL-UNNAMED",
                    "--add-opens=java.base/java.text=ALL-UNNAMED",
                    "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED",
                    "--add-opens=java.desktop/java.awt.font=ALL-UNNAMED",
                )
            }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

tasks.withType<Test>().configureEach {
    dependsOn(":mobile:processDebugManifest", ":wear:processDebugManifest")
    val repoDir = rootProject.layout.projectDirectory
    inputs.files(
        repoDir.file("AGENTS.md"),
        repoDir.file("settings.gradle.kts"),
        repoDir.file("build.gradle.kts"),
        repoDir.file("gradle.properties"),
        repoDir.file("gradle/libs.versions.toml"),
        repoDir.file("gradle/gradle-daemon-jvm.properties"),
        repoDir.file("gradle/wrapper/gradle-wrapper.properties"),
        repoDir.file("docs/THIRD_PARTY_NOTICES.md"),
        repoDir.file("WearDoCompanion/app/build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml"),
        repoDir.file("WearDoWatch/app/build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml"),
    ).withPropertyName("weardoComplianceFiles").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(
        repoDir.asFileTree.matching {
            include(
                "shared/**/build.gradle.kts",
                "shared/**/src/**",
                "WearDoCompanion/**/build.gradle.kts",
                "WearDoCompanion/**/src/**",
                "WearDoWatch/**/build.gradle.kts",
                "WearDoWatch/**/src/**",
                "e2e/**/build.gradle.kts",
                "e2e/**/src/**",
            )
            exclude("**/build/**", "**/.gradle/**")
        },
    ).withPropertyName("weardoRepoSources").withPathSensitivity(PathSensitivity.RELATIVE)
}

dependencies {
    api(project(":shared:model"))
    api(project(":shared:caldav"))
    api(project(":shared:data"))
    api(project(":shared:sync"))

    implementation(libs.androidx.core.ktx)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)

    api(libs.junit)
    api(libs.kotlin.test)
    api(libs.truth)
    api(libs.robolectric)
    api(libs.androidx.test.core)
    api(libs.androidx.test.core.ktx)
    api(libs.androidx.junit)
    api(libs.kotlinx.coroutines.test)
    api(libs.kotlinx.serialization.json)
    api(libs.okhttp)
    api(libs.okhttp.mockwebserver)
    api(libs.okhttp.mockwebserver.junit4)
    api(libs.androidx.room.runtime)
    api(libs.androidx.room.ktx)
    api(libs.androidx.room.testing)
    api(libs.androidx.datastore.preferences)
    api(libs.androidx.work.runtime.ktx)
    api(libs.androidx.work.testing)
    api(libs.androidx.wear.remote.interactions)
}
