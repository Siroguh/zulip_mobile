plugins {
    alias(libs.plugins.application)
    alias(libs.plugins.compose)
}

// Let Android load individual glyphs on demand without unpacking a second archive at runtime.
abstract class EmojiAssets : DefaultTask() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.NAME_ONLY) abstract val archives: ConfigurableFileCollection
    @get:OutputDirectory abstract val output: DirectoryProperty
    @get:Inject abstract val files: FileSystemOperations
    @get:Inject abstract val zip: ArchiveOperations

    @TaskAction fun unpack() {
        files.sync {
            into(output)
            for (file in archives) {
                from(zip.zipTree(file)) { into("emoji/${file.nameWithoutExtension.removePrefix("emoji-")}") }
            }
        }
    }
}

androidComponents.onVariants { variant ->
    val unpack = tasks.register<EmojiAssets>("${variant.name}EmojiAssets") {
        archives.from("../../shared/emoji-google.zip", "../../shared/emoji-twitter.zip")
    }
    variant.sources.assets?.addGeneratedSourceDirectory(unpack, EmojiAssets::output)
}

android {
    namespace = "chat.zurill.android"
    compileSdk { version = release(37) { minorApiLevel = 1 } }

    defaultConfig {
        applicationId = "chat.zurill.android"
        minSdk = 33
        targetSdk = 37
        versionCode = 19
        versionName = "0.1.18"
    }

    // Keep the universal APK under Tangled's 50 MiB artifact limit.
    packaging.dex.useLegacyPackaging = true
    buildFeatures { compose = true }
    sourceSets["debug"].assets.srcDir("../../shared/fixtures")
    buildTypes.named("release") {
        isMinifyEnabled = true
        isShrinkResources = true
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "release.pro")
    }
    providers.gradleProperty("zurillPushResources").orNull?.let { sourceSets["debug"].res.srcDir(it) }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Host tests use the desktop native libraries. The Android binding targets Java 21 before D8.
configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    exclude(group = "com.goterl", module = "lazysodium-android")
}

dependencies {
    implementation(libs.firebase.messaging)
    implementation(libs.sodium) { exclude(group = "net.java.dev.jna") }
    implementation(libs.jna) { artifact { type = "aar"; extension = "aar" } }
    testImplementation(libs.jna)
    testImplementation(libs.desktop.sodium)
    implementation(project(":core"))
    implementation(project(":merfolk"))
    debugImplementation(testFixtures(project(":core")))
    implementation(project(":server"))
    debugImplementation(testFixtures(project(":server")))
    implementation(libs.datastore)
    implementation(libs.coroutines)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material)
    implementation(libs.activity)
    implementation(libs.browser)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    implementation(libs.zxing)
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    implementation(libs.lifecycle.compose)
    implementation(libs.lifecycle.viewmodel)
}
