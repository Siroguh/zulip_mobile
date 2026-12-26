import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.ZipFile;

/** Inspect the packaged files, including merged resources and all DEX splits. Requires only JDK 17. */
class CheckRelease {
    private static final List<String> forbidden = List.of(
        "demo.example.org", "demo-only", "Try Demo Workspace", "Northstar · Demo", "demo_drafts_hint",
        "spectator_demo", "Browse the demo as a spectator", "Explorar la demo como espectador",
        "demo_alerts_since", "demo_guide_dismissed", "demo-sample", "invite_simulat", "invite_demo", "writer_demo",
        "writer_sample", "gif_demo", "leave_demo", "alert_demo", "alert_pause_demo", "instant_demo", "push_demo",
        "push_simulat", "deactivate_demo", "demo_server", "demo_password", "demo_email", "personal_key_demo",
        "guide_demo", "summary_demo", "demo_exports", "offline_demo", "create_user_demo", "demo/gifs/",
        "Lchat/zurill/server/Demo", "Lchat/zurill/core/MemoryFiles;", "Lorg/junit/", "Lmockwebserver3/",
        "Lokhttp3/mockwebserver/", "Landroidx/test/runner/", "FixtureReceiver", "Thanks for the update! I’ll review"
    );

    private static boolean contains(String raw, String token) {
        return raw.contains(new String(token.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1)) ||
            raw.contains(new String(token.getBytes(StandardCharsets.UTF_16LE), StandardCharsets.ISO_8859_1));
    }

    public static void main(String[] args) throws IOException {
        var violations = new ArrayList<String>();
        try (var apk = new ZipFile(args[0]); var fixtures = Files.walk(Path.of(args[1]))) {
            var root = Path.of(args[1]);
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
                        for (String token : List.of("debuggable", "testOnly", "instrumentation", "networkSecurityConfig"))
                            if (contains(raw, token)) violations.add(name + ": " + token);
                    }
                }
            }
            for (String required : List.of("AndroidManifest.xml", "classes.dex", "resources.arsc", "pygments.tsv", "zulip-emoji.tsv")) {
                if (apk.getEntry(required) == null) violations.add("missing " + required);
            }
        }
        if (!violations.isEmpty()) throw new IllegalStateException("Unexpected release contents (" + violations.size() + "): " +
            violations.stream().limit(10).toList());
        System.out.println("Release contents checked: " + Path.of(args[0]).getFileName());
    }
}
