plugins {
    alias(libs.plugins.jvm)
    alias(libs.plugins.serialization)
}
kotlin { jvmToolchain(17) }

sourceSets.test { resources.srcDir("../../shared/fixtures") }

dependencies {
    api(project(":core"))
    implementation(libs.coroutines)
    implementation(libs.json)
    implementation(libs.okhttp)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
}
