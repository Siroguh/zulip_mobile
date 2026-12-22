plugins {
    `java-test-fixtures`
    alias(libs.plugins.jvm)
}
kotlin { jvmToolchain(17) }
sourceSets.main { resources.srcDirs("../../shared/emoji", "../../shared/code") }

dependencies {
    implementation(libs.coroutines)
    implementation(libs.jsoup)
    implementation(libs.re2j)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
}
