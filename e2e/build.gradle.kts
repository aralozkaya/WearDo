plugins {
    base
}

val testDebugUnitTest = tasks.register("testDebugUnitTest") {
    group = "verification"
    description = "Runs the full WearDo E2E test suite across core, mobile, wear, and crossapp."
    dependsOn(
        ":e2e:core:testDebugUnitTest",
        ":e2e:mobile:testDebugUnitTest",
        ":e2e:wear:testDebugUnitTest",
        ":e2e:crossapp:testDebugUnitTest",
    )
}

tasks.named("check") {
    dependsOn(testDebugUnitTest)
}
