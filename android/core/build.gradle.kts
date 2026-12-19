plugins { alias(libs.plugins.jvm) }
kotlin { jvmToolchain(17) }

dependencies {
    implementation(libs.coroutines)
    implementation(libs.jsoup)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
}
