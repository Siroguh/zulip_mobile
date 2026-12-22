plugins {
    `java-test-fixtures`
    alias(libs.plugins.jvm)
    alias(libs.plugins.serialization)
}
kotlin { jvmToolchain(17) }

// Let the in-memory client reuse the internal wire decoders without exposing them to the app.
kotlin.target.compilations.named("testFixtures") { associateWith(kotlin.target.compilations.getByName("main")) }

sourceSets.test { resources.srcDir("../../shared/fixtures") }

dependencies {
    api(project(":core"))
    implementation(libs.coroutines)
    implementation(libs.json)
    implementation(libs.okhttp)
    testFixturesImplementation(libs.json)
    testFixturesImplementation(libs.coroutines)
    testFixturesImplementation(libs.okhttp)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
}
