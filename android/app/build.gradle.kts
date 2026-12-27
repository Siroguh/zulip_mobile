import groovy.json.JsonSlurper
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipInputStream
import org.gradle.api.artifacts.component.ModuleComponentIdentifier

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

// Keep each coordinate paired with its actual archive, even when two artifacts have the same filename.
data class RuntimeArchive(
    @get:Input val id: String,
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) val file: File,
)

class LicenseReport {
    private data class Reference(val id: String, val label: String, val google: Boolean)
    private val notices = linkedMapOf<String, MutableList<Reference>>()

    private fun include(text: String, reference: Reference) {
        require(text.isNotBlank()) { "Empty notice: $reference" }
        notices.getOrPut(text) { mutableListOf() }.add(reference)
    }

    private fun scan(id: String, archive: ByteArray) {
        val metadata = mutableMapOf<String, ByteArray>()
        ZipInputStream(archive.inputStream()).use { zip ->
            var entry = requireNotNull(zip.nextEntry) { "Empty or invalid archive: $id" }
            while (true) {
                val path = entry.name
                val name = path.substringAfterLast('/')
                when {
                    path.endsWith(".jar", ignoreCase = true) -> scan(id, zip.readBytes())
                    name == "third_party_licenses.json" || name == "third_party_licenses.txt" ->
                        require(metadata.put(path, zip.readBytes()) == null) { "Duplicate $path in $id" }
                    path.startsWith("META-INF/", ignoreCase = true) &&
                        (name.startsWith("LICENSE", true) || name.startsWith("NOTICE", true)) ->
                        include(zip.readBytes().decodeToString(throwOnInvalidSequence = true), Reference(id, name, false))
                }
                entry = zip.nextEntry ?: break
            }
        }

        // Google's offsets count UTF-8 bytes. Several labels can share the same range.
        for (base in metadata.keys.map { it.substringBeforeLast('.') }.distinct()) {
            val index = JsonSlurper().parse(metadata.getValue("$base.json"), "UTF-8") as Map<*, *>
            val bytes = metadata.getValue("$base.txt")
            require(index.isEmpty() == bytes.isEmpty()) { "Incomplete $base in $id" }
            for ((label, range) in index) {
                range as Map<*, *>
                val start = range["start"] as Int
                val length = range["length"] as Int
                val text = bytes.decodeToString(start, Math.addExact(start, length), throwOnInvalidSequence = true)
                include(text, Reference(id, label as String, true))
            }
        }
    }

    private fun verifyAndScan(archives: List<RuntimeArchive>, lock: File): Map<String, String> {
        val licenses = sortedMapOf<String, String>()
        val expected = sortedSetOf<String>()
        for (line in lock.readLines().filterNot { it.startsWith('#') }) {
            val fields = line.split('\t')
            require(fields.size == 3 && fields[2].isNotBlank()) { "Invalid license row: $line" }
            val (id, sha256, license) = fields
            require(licenses.put(id, license) == null) { "Duplicate license row: $id" }
            expected.add("$id\t$sha256")
        }
        val actual = sortedSetOf<String>()
        for ((id, file) in archives) {
            val bytes = file.readBytes()
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val row = "$id\t${HexFormat.of().formatHex(digest)}"
            if (actual.add(row) && row in expected) scan(id, bytes)
        }
        check(expected.isNotEmpty() && expected == actual) {
            buildString {
                appendLine("Review releaseRuntimeClasspath changes and update gradle/third-party.tsv:")
                for (row in expected - actual) appendLine("- $row")
                for (row in actual - expected) appendLine("+ $row")
            }
        }
        return licenses
    }

    fun generate(archives: List<RuntimeArchive>, lock: File, bundled: File, output: File) {
        val licenses = verifyAndScan(archives, lock)
        val existing = bundled.listFiles()!!.filter { it.extension == "txt" }.sortedBy { it.name }
        val byText = existing.associateBy({ it.readText() }, { it.name })
        val used = existing.mapTo(sortedSetOf(String.CASE_INSENSITIVE_ORDER)) { it.name }
        check(used.add("Components.txt")) { "Components.txt is generated" }
        check(used.add("Zurill.txt")) { "Zurill.txt is generated from LICENSE" }
        check(output.deleteRecursively() && output.mkdirs())
        val references = licenses.keys.associateWith { sortedSetOf<String>() }
        for ((text, sources) in notices) {
            val filename = byText[text] ?: run {
                val first = sources.first()
                val title = when {
                    first.google -> "Google-${sources.map { it.label }.distinct().singleOrNull() ?: "Shared"}"
                    sources.size > 1 -> "Library-${first.id.substringBefore('.')}-Shared"
                    else -> "Library-${first.id.split(':')[1]}-${first.label.substringBefore('.')}"
                }
                val stem = title.replace(Regex("[^A-Za-z0-9.-]+"), "-")
                var name = "$stem.txt"
                var suffix = 2
                while (!used.add(name)) name = "$stem-${suffix++}.txt"
                output.resolve(name).writeText(text)
                name
            }
            for (source in sources) references.getValue(source.id).add("${source.label}: $filename")
        }
        output.resolve("Components.txt").writeText(buildString {
            appendLine("Android runtime dependencies before shrinking")
            appendLine("Each entry gives the published license and any notices embedded in the archive.")
            appendLine("Open the named documents in the licenses list. Additional notices are listed separately.")
            for ((id, license) in licenses) {
                appendLine()
                appendLine(id)
                appendLine(license)
                for (notice in references.getValue(id)) appendLine("  $notice")
            }
        })
    }
}

abstract class LicenseAssets : DefaultTask() {
    @get:Nested abstract val archives: ListProperty<RuntimeArchive>
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val lock: RegularFileProperty
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val bundled: DirectoryProperty
    @get:OutputDirectory abstract val output: DirectoryProperty

    @TaskAction fun generate() {
        LicenseReport().generate(archives.get(), lock.get().asFile, bundled.get().asFile, output.dir("licenses").get().asFile)
    }
}

abstract class LegalAssets : DefaultTask() {
    @get:InputFile abstract val generator: RegularFileProperty
    @get:InputDirectory abstract val documents: DirectoryProperty
    @get:InputFile abstract val license: RegularFileProperty
    @get:OutputDirectory abstract val output: DirectoryProperty
    @get:Inject abstract val runner: ExecOperations

    init {
        // Gradle tracks changes to known outputs but ignores added files in an output directory.
        outputs.upToDateWhen { output.get().asFile.walkTopDown().count { it.isFile } == 9 }
    }

    @TaskAction fun generate() {
        val directory = output.get().asFile
        check(directory.deleteRecursively())
        runner.exec {
            workingDir(documents.get().asFile.parentFile)
            commandLine(File(System.getProperty("java.home"), "bin/java"), generator.get().asFile, "--generate-legal", directory)
        }
    }
}

androidComponents.onVariants { variant ->
    val legal = tasks.register<LegalAssets>("${variant.name}LegalAssets") {
        generator.set(rootProject.layout.projectDirectory.file("scripts/CheckRelease.java"))
        documents.set(rootProject.layout.projectDirectory.dir("legal"))
        license.set(rootProject.layout.projectDirectory.file("../LICENSE"))
    }
    requireNotNull(variant.sources.assets).addGeneratedSourceDirectory(legal, LegalAssets::output)

    val unpack = tasks.register<EmojiAssets>("${variant.name}EmojiAssets") {
        archives.from("../../shared/emoji-google.zip", "../../shared/emoji-twitter.zip")
    }
    variant.sources.assets?.addGeneratedSourceDirectory(unpack, EmojiAssets::output)

    // Both APKs document the release graph, excluding local projects and debug test fixtures.
    val licenses = tasks.register<LicenseAssets>("${variant.name}LicenseAssets") {
        lock.set(rootProject.layout.projectDirectory.file("gradle/third-party.tsv"))
        bundled.set(layout.projectDirectory.dir("src/main/assets/licenses"))
        val runtime = configurations.getByName("releaseRuntimeClasspath").incoming.artifactView {
            componentFilter { it is ModuleComponentIdentifier }
        }
        archives.set(runtime.artifacts.resolvedArtifacts.map { resolved ->
            resolved.map { RuntimeArchive(it.id.componentIdentifier.displayName, it.file) }
                .distinct().sortedBy { it.id }
        })
    }
    requireNotNull(variant.sources.assets).addGeneratedSourceDirectory(licenses, LicenseAssets::output)
}

android {
    namespace = "chat.zurill.android"
    compileSdk { version = release(37) { minorApiLevel = 1 } }

    defaultConfig {
        applicationId = "chat.zurill.android"
        minSdk = 33
        targetSdk = 37
        versionCode = 23
        versionName = "0.1.22"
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
