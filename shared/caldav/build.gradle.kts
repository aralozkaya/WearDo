plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

tasks.withType<Test>().configureEach {
    systemProperty("weardo.liveCaldavTest", System.getProperty("weardo.liveCaldavTest") ?: "false")
    System.getProperty("weardo.liveCaldavEnvFile")?.let {
        systemProperty("weardo.liveCaldavEnvFile", it)
    }
}

dependencies {
    implementation(project(":shared:model"))
    api(libs.okhttp)
    implementation(libs.biweekly)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
    testImplementation(libs.truth)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.okhttp.mockwebserver.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
}
