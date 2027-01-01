plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "org.aralozkaya.weardo.e2e.crossapp"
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
                test.systemProperty("weardo.liveCaldavTest", System.getProperty("weardo.liveCaldavTest") ?: "false")
                System.getProperty("weardo.liveCaldavEnvFile")?.let {
                    test.systemProperty("weardo.liveCaldavEnvFile", it)
                }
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
}

dependencies {
    implementation(project(":mobile:feature"))
    implementation(project(":wear:feature"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.wear.compose.material3)
    implementation(libs.androidx.wear.compose.foundation)
    implementation(libs.androidx.wear.compose.navigation)

    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(project(":e2e:core"))
    testImplementation(project(":e2e:mobile"))
    testImplementation(libs.androidx.compose.ui)
    testImplementation(libs.androidx.activity.compose)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.androidx.wear.tiles)
    testImplementation(libs.androidx.wear.tiles.renderer)
    testImplementation(libs.androidx.wear.tiles.testing)
    testImplementation(libs.androidx.wear.protolayout)
    testImplementation(libs.androidx.wear.protolayout.material3)
    testImplementation(libs.androidx.wear.protolayout.testing)
    testImplementation(libs.androidx.wear.watchface.complications)
    testImplementation(libs.androidx.wear.watchface.complications.data)
    testImplementation(libs.androidx.wear.watchface.complications.data.source)
    testImplementation(libs.androidx.work.testing)
    testImplementation(libs.play.services.wearable)
}
