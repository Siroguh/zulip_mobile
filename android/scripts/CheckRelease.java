import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipFile;

/** Inspect the packaged files, including merged resources and all DEX splits. Requires only JDK 17. */
class CheckRelease {
    private static final String zurillLicense = "licenses/Zurill.txt";
    private static final String vendoredAssets = "licenses|sources|katex.*|pele.*";
    private static final List<String> forbidden = List.of(
        "demo.example.org", "demo-only", "Try Demo Workspace", "Northstar · Demo", "demo_drafts_hint",
        "spectator_demo", "Browse the demo as a spectator", "Explorar la demo como espectador",
        "demo_alerts_since", "demo_guide_dismissed", "demo-sample", "invite_simulat", "invite_demo", "writer_demo",
        "writer_sample", "gif_demo", "leave_demo", "alert_demo", "alert_pause_demo", "instant_demo", "push_demo",
        "push_simulat", "deactivate_demo", "demo_server", "demo_password", "demo_email", "personal_key_demo",
        "guide_demo", "summary_demo", "demo_exports", "offline_demo", "create_user_demo", "demo/gifs/",
        "Lchat/zurill/server/Demo", "Lchat/zurill/core/MemoryFiles;", "Lorg/junit/", "Lmockwebserver3/",
        "Lokhttp3/mockwebserver/", "Landroidx/test/runner/", "FixtureReceiver", "Thanks for the update! I’ll review",
        "tenor.googleapis.com", "api.giphy.com", "api.klipy.com", "tenor_api_key", "giphy_api_key", "klipy_api_key"
    );

    private static boolean contains(String raw, String token) {
        return raw.contains(new String(token.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1)) ||
            raw.contains(new String(token.getBytes(StandardCharsets.UTF_16LE), StandardCharsets.ISO_8859_1));
    }

    private static String sha256(byte[] bytes) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    // Enumerate independently of the lock so additions require review, too. Ignore build outputs.
    private static Map<String, String> bundled(Path repo) throws IOException, NoSuchAlgorithmException {
        var files = new ArrayList<Path>();
        var assets = repo.resolve("android/app/src/main/assets");
        var res = repo.resolve("android/app/src/main/res");
        try (var paths = Files.walk(assets)) {
            paths.filter(path -> assets.relativize(path).getName(0).toString().matches(vendoredAssets)).forEach(files::add);
        }
        try (var paths = Files.walk(res)) {
            paths.filter(path -> path.getFileName().toString().startsWith("ms_") ||
                res.relativize(path).getName(0).toString().startsWith("font")).forEach(files::add);
        }
        for (String folder : List.of("shared/code", "shared/emoji")) {
            try (var tables = Files.walk(repo.resolve(folder))) { tables.forEach(files::add); }
        }
        for (String folder : List.of("shared", "android/merfolk")) {
            try (var archives = Files.newDirectoryStream(repo.resolve(folder), "*.zip")) { archives.forEach(files::add); }
        }
        var hashes = new TreeMap<String, String>();
        for (Path file : files) {
            if (Files.isSymbolicLink(file)) throw new IOException("Unexpected bundled symlink: " + file);
            if (Files.isDirectory(file)) continue;
            String name = repo.relativize(file).toString().replace(File.separatorChar, '/');
            hashes.put(name, sha256(Files.readAllBytes(file)));
        }
        return hashes;
    }

    private static List<String> inventory(Map<String, String> hashes) {
        return hashes.entrySet().stream().map(file -> file.getValue() + "  " + file.getKey()).toList();
    }

    private static void checkBundled(ZipFile apk, Path repo, List<String> violations) throws IOException, NoSuchAlgorithmException {
        var hashes = bundled(repo);
        var expected = Files.readAllLines(repo.resolve("android/gradle/bundled.sha256"));
        var actual = inventory(hashes);
        if (!expected.equals(actual)) {
            violations.add("review android/gradle/bundled.sha256 (--list-bundled)");
            for (String row : expected) if (!actual.contains(row)) violations.add("- " + row);
            for (String row : actual) if (!expected.contains(row)) violations.add("+ " + row);
        }

        var reviewed = checkComponents(apk, repo, violations);
        // The app license has its own byte check and cannot stand in for a dependency notice.
        if (!reviewed.add("assets/" + zurillLicense)) violations.add("app license referenced in Components.txt");
        // Android transforms resources and unpacks emoji. Assets and TSVs should survive byte-for-byte.
        for (var file : hashes.entrySet()) {
            String path = file.getKey();
            String name;
            if (path.startsWith("android/app/src/main/assets/")) name = path.substring("android/app/src/main/".length());
            else if (path.startsWith("shared/code/") || path.startsWith("shared/emoji/")) name = path.split("/", 3)[2];
            else continue;
            reviewed.add(name);
            var entry = apk.getEntry(name);
            if (entry == null) violations.add("missing " + name);
            else try (var input = apk.getInputStream(entry)) {
                if (!file.getValue().equals(sha256(input.readAllBytes()))) violations.add("changed " + name);
            }
        }
        // Also reject additions from variant overlays or generated directories.
        for (var entry : Collections.list(apk.entries())) {
            String name = entry.getName();
            if (!entry.isDirectory() && name.startsWith("assets/") && name.split("/", 3)[1].matches(vendoredAssets)
                    && !reviewed.remove(name)) violations.add("unreviewed or duplicate " + name);
        }
    }

    private static Set<String> checkComponents(ZipFile apk, Path repo, List<String> violations) throws IOException {
        var licenses = new TreeMap<String, String>();
        for (String row : Files.readAllLines(repo.resolve("android/gradle/third-party.tsv"))) {
            if (row.startsWith("#")) continue;
            String[] fields = row.split("\t");
            if (fields.length != 3 || licenses.put(fields[0], fields[2]) != null)
                throw new IOException("Invalid or duplicate third-party.tsv row: " + row);
        }
        String prefix = "assets/licenses/";
        var documents = new TreeSet<String>();
        var index = apk.getEntry(prefix + "Components.txt");
        if (index == null) {
            violations.add("missing " + prefix + "Components.txt");
            return documents;
        }
        String[] sections;
        try (var input = apk.getInputStream(index)) {
            sections = new String(input.readAllBytes(), StandardCharsets.UTF_8).split("\n\n");
        }
        // LicenseReport writes a header, then one paragraph per coordinate, license and notice list.
        for (int i = 1; i < sections.length; i++) {
            String[] lines = sections[i].split("\n");
            if (lines.length < 2 || !lines[1].equals(licenses.remove(lines[0])))
                violations.add("unexpected component or license: " + lines[0]);
            for (int j = 2; j < lines.length; j++) {
                if (!lines[j].matches("  .+: [A-Za-z0-9._-]+\\.txt")) violations.add("invalid notice for " + lines[0]);
                else documents.add(prefix + lines[j].substring(lines[j].lastIndexOf(": ") + 2));
            }
        }
        for (String id : licenses.keySet()) violations.add("missing component: " + id);
        if (documents.isEmpty()) violations.add("no notices in Components.txt");
        for (String name : documents) {
            var entry = apk.getEntry(name);
            if (entry == null || entry.getSize() <= 0) violations.add("missing or empty " + name);
        }
        documents.add(index.getName());
        return documents;
    }

    private static byte[] document(Path source) throws IOException {
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Expected file: " + source);
        byte[] bytes = Files.readAllBytes(source);
        if (StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().isBlank())
            throw new IOException("Empty document: " + source);
        return bytes;
    }

    private static Map<String, byte[]> legalAssets(Path repo) throws IOException {
        var assets = new TreeMap<String, byte[]>();
        assets.put(zurillLicense, document(repo.resolve("LICENSE")));
        for (String language : List.of("en", "es")) {
            for (String section : List.of("privacy", "terms", "services", "sources")) {
                String name = "legal/" + language + "/" + section + ".txt";
                assets.put(name, document(repo.resolve("android").resolve(name)));
            }
        }
        return assets;
    }

    private static void generateLegal(Path repo, Path output) throws IOException {
        var assets = legalAssets(repo);
        // Gradle removes its previous output first. Never merge with an old asset tree.
        Files.createDirectories(output.getParent());
        Files.createDirectory(output);
        for (var asset : assets.entrySet()) {
            var file = output.resolve(asset.getKey());
            Files.createDirectories(file.getParent());
            Files.write(file, asset.getValue());
        }
    }

    private static void checkLegal(ZipFile apk, Path repo, List<String> violations) throws IOException {
        var assets = legalAssets(repo);
        for (var entry : Collections.list(apk.entries())) {
            String name = entry.getName();
            if (entry.isDirectory() || !(name.startsWith("assets/legal/") || name.equals("assets/" + zurillLicense))) continue;
            byte[] expected = assets.remove(name.substring("assets/".length()));
            if (expected == null) violations.add("unreviewed or duplicate " + name);
            else try (var input = apk.getInputStream(entry)) {
                if (!Arrays.equals(expected, input.readNBytes(expected.length + 1))) violations.add("changed " + name);
            }
        }
        for (String name : assets.keySet()) violations.add("missing assets/" + name);
    }

    public static void main(String[] args) throws IOException, NoSuchAlgorithmException {
        Path checkout = Path.of("..").toAbsolutePath().normalize();
        if (args.length == 1 && args[0].equals("--list-bundled")) {
            inventory(bundled(checkout)).forEach(System.out::println);
            return;
        }
        if (args.length == 2 && args[0].equals("--generate-legal")) {
            generateLegal(checkout, Path.of(args[1]).toAbsolutePath());
            return;
        }
        var violations = new ArrayList<String>();
        if (args.length == 2 && args[0].equals("--check-legal")) {
            try (var apk = new ZipFile(args[1])) { checkLegal(apk, checkout, violations); }
            if (!violations.isEmpty()) throw new IllegalStateException("Unexpected legal assets: " + violations);
            return;
        }
        try (var apk = new ZipFile(args[0]); var fixtures = Files.walk(Path.of(args[1]))) {
            var root = Path.of(args[1]);
            var repo = root.toAbsolutePath().normalize().getParent().getParent();
            checkBundled(apk, repo, violations);
            checkLegal(apk, repo, violations);
            fixtures.filter(Files::isRegularFile).map(root::relativize).map(path -> "assets/" + path)
                .filter(name -> apk.getEntry(name) != null).forEach(violations::add);
            for (var entry : Collections.list(apk.entries())) {
                String name = entry.getName();
                if (name.startsWith("demo/") || name.startsWith("assets/demo/") || name.startsWith("assets/fixtures/")) {
                    violations.add(name);
                }
                if (!name.endsWith(".dex") && !name.equals("resources.arsc") && !name.equals("AndroidManifest.xml")) continue;
                try (var input = apk.getInputStream(entry)) {
                    byte[] data = input.readAllBytes();
                    String raw = new String(data, StandardCharsets.ISO_8859_1);
                    for (String token : forbidden) {
                        if (contains(raw, token)) violations.add(name + ": " + token);
                    }
                    if (name.equals("AndroidManifest.xml")) {
                        for (String token : List.of("debuggable", "testOnly", "instrumentation", "networkSecurityConfig",
                                "FirebaseInitProvider", "FirebaseInstanceIdReceiver", "com.google.firebase.MESSAGING_EVENT"))
                            if (contains(raw, token)) violations.add(name + ": " + token);
                    }
                    if (name.equals("resources.arsc")) {
                        for (String token : List.of("google_app_id", "gcm_defaultSenderId", "google_api_key", "google_storage_bucket"))
                            if (contains(raw, token)) violations.add(name + ": " + token);
                    }
                }
            }
            for (String required : List.of("AndroidManifest.xml", "classes.dex", "resources.arsc", "pygments.tsv", "zulip-emoji.tsv",
                    "assets/licenses/MPL-2.0.txt",
                    "assets/sources/LazySodium-5.2.0.zip", "assets/sources/PublicSuffixList-5.5.1.zip")) {
                if (apk.getEntry(required) == null) violations.add("missing " + required);
            }
        }
        if (!violations.isEmpty()) throw new IllegalStateException("Unexpected release contents (" + violations.size() + "): " +
            violations.stream().limit(10).toList());
        System.out.println("Release contents checked: " + Path.of(args[0]).getFileName());
    }
}
