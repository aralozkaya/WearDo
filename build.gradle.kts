plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
}

val resolvedAppVersion = WearDoVersioning.resolve(project)

tasks.register("printVersion") {
    group = "versioning"
    description = "Prints the normalized WearDo versionName and versionCode."
    val versionName = resolvedAppVersion.versionName
    val versionCode = resolvedAppVersion.versionCode
    doLast {
        println("versionName=$versionName")
        println("versionCode=$versionCode")
    }
}
