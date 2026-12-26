import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

/** Generate the public disclosures and check them again in the exact APK presented for signing. */
class CheckPublisher {
    private static final List<String> fields = List.of("seller", "rightsHolder", "country", "address",
        "registration", "supportEmail", "privacyEmail", "privacyUrl");

    private static Map<String, String> publisher(Path file) throws IOException {
        if (!file.isAbsolute() || file.toRealPath().startsWith(Path.of("..").toRealPath()))
            throw new IllegalArgumentException("Use an absolute publisher path outside the repository");
        var values = new HashMap<String, String>();
        for (String line : Files.readAllLines(file)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            var pair = line.split("=", 2);
            if (pair.length != 2 || !fields.contains(pair[0]) || values.put(pair[0], pair[1].strip()) != null)
                throw new IllegalArgumentException("Unexpected or repeated publisher field");
        }
        for (String field : fields) {
            String value = values.getOrDefault(field, "");
            if (value.isBlank() || value.length() > 512 || value.chars().anyMatch(Character::isISOControl) ||
                value.matches("(?i).*(\\b(todo|tbd|placeholder|example|localhost)\\b|[<>]|\\{\\{).*"))
                throw new IllegalArgumentException("Missing or invalid publisher field: " + field);
            if (field.endsWith("Email") && !value.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+"))
                throw new IllegalArgumentException("Invalid contact: " + field);
        }
        URI policy = URI.create(values.get("privacyUrl"));
        if (!"https".equals(policy.getScheme()) || policy.getHost() == null || !policy.getHost().contains(".") ||
            policy.getUserInfo() != null || policy.getQuery() != null)
            throw new IllegalArgumentException("Use the public HTTPS address of the privacy policy");
        return values;
    }

    private static String header(Map<String, String> values, boolean spanish) {
        if (values.isEmpty()) return spanish ? "Versión de evaluación. No se ofrece a la venta.\n\n" :
            "Evaluation build. Not for sale.\n\n";
        String[] labels = spanish ? new String[]{"Vendedor", "Titular de los derechos", "País", "Dirección",
            "Datos fiscales y registrales", "Asistencia", "Privacidad", "Política de privacidad"} :
            new String[]{"Seller", "Rights holder", "Country", "Address", "Tax and registration details",
            "Support", "Privacy contact", "Privacy policy"};
        var text = new StringBuilder();
        for (int i = 0; i < fields.size(); i++)
            text.append(labels[i]).append(": ").append(values.get(fields.get(i))).append('\n');
        return text.append('\n').toString();
    }

    // Run from android/. Only Gradle generation can omit a publisher; verification never can.
    public static void main(String[] args) throws IOException {
        boolean generate = args[0].equals("--generate");
        var values = generate && args.length == 2 ? Map.<String, String>of() : publisher(Path.of(args[args.length - 1]));
        try (ZipFile apk = generate ? null : new ZipFile(args[0])) {
            for (String language : List.of("en", "es")) {
                String prefix = header(values, language.equals("es"));
                for (String document : List.of("terms", "privacy", "services", "sources")) {
                    String name = "legal/" + language + "/" + document + ".txt";
                    String body = Files.readString(Path.of(name));
                    if (body.isBlank()) throw new IOException("Empty document: " + name);
                    String expected = prefix + body;
                    if (generate) {
                        Path output = Path.of(args[1]).resolve(name);
                        Files.createDirectories(output.getParent());
                        Files.writeString(output, expected);
                    } else {
                        var entry = apk.getEntry("assets/" + name);
                        if (entry == null) throw new IOException("Missing " + name);
                        try (var stream = apk.getInputStream(entry)) {
                            if (!expected.equals(new String(stream.readAllBytes(), StandardCharsets.UTF_8)))
                                throw new IOException("Evaluation build or unreviewed publisher documents: " + name);
                        }
                    }
                }
            }
        }
    }
}
