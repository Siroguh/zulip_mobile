plugins { id("com.android.library") }

// Only the upstream Kotlin engine, Android text measurement and Canvas backend.
// Keep the sources offline and isolated from Zurill's Kotlin compiler opt-ins.
abstract class MerfolkSources : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NAME_ONLY) abstract val archive: RegularFileProperty
    @get:OutputDirectory abstract val output: DirectoryProperty
    @get:Inject abstract val files: FileSystemOperations
    @get:Inject abstract val archives: ArchiveOperations

    @TaskAction fun unpack() {
        files.sync {
            from(archives.zipTree(archive))
            into(output)
        }
    }
}

val upstream = layout.projectDirectory.file("merfolk-${libs.versions.merfolk.get()}.zip")
androidComponents.onVariants { variant ->
    val unpack = tasks.register<MerfolkSources>("${variant.name}MerfolkSources") { archive.set(upstream) }
    variant.sources.kotlin?.addGeneratedSourceDirectory(unpack, MerfolkSources::output)
}

android {
    namespace = "chat.zurill.merfolk"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig { minSdk = 33 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions.optIn.addAll("com.makeramen.merfolk.core.MerfolkInternal", "com.makeramen.merfolk.core.MerfolkPreview")
}

dependencies {
    implementation(libs.core.ktx)
    constraints { implementation(libs.lifecycle.runtime) }
}
