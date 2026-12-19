plugins { alias(libs.plugins.jvm) }
kotlin { jvmToolchain(17) }
sourceSets.main { resources.srcDir("../../shared/emoji") }

dependencies {
    implementation(libs.coroutines)
    implementation(libs.jsoup)
    implementation(libs.re2j)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
}
