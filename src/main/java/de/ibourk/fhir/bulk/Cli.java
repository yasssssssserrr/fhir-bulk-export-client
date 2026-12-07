package de.ibourk.fhir.bulk;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWK;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Command line: {@code keygen} writes a signing key and the JWKS to publish; {@code export} runs a system-level
 * bulk export. Exit codes: 0 ok, 1 failure, 2 usage, 3 export finished but the server reported errors or a file
 * failed verification.
 */
public final class Cli {

    static final long DEFAULT_MAX_BYTES = 2L << 30;
    private static final String USAGE = """
            Usage:
              keygen --out DIR [--alg ES384|RS384]
              export --fhir-url URL --out DIR [--type Patient,Observation] [--max-wait-minutes 30] [--max-bytes N]
                     [--client-id ID --key private.jwk.json [--token-url URL] [--scope system/*.rs]]
            Without --client-id the export runs unauthenticated (only for servers that allow it).
            --token-url defaults to the token_endpoint in the server's .well-known/smart-configuration.""";

    private Cli() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length == 0) {
            err.println(USAGE);
            return 2;
        }
        try {
            Map<String, String> options = options(args);
            return switch (args[0]) {
                case "keygen" -> keygen(options, out);
                case "export" -> export(options, out);
                default -> usage(err, "unknown command " + args[0]);
            };
        } catch (IllegalArgumentException e) {
            return usage(err, e.getMessage());
        } catch (BulkException e) {
            err.println("Error: " + e.getMessage());
            return 1;
        }
    }

    private static int keygen(Map<String, String> o, PrintStream out) {
        JWK key = ClientKeys.generate(JWSAlgorithm.parse(o.getOrDefault("alg", "ES384")));
        Path dir = Path.of(required(o, "out"));
        try {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("private.jwk.json"), key.toJSONString(), StandardCharsets.UTF_8);
            Files.writeString(dir.resolve("jwks.json"), ClientKeys.publicJwks(key), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new BulkException("Cannot write keys: " + e.getMessage(), e);
        }
        out.println("Wrote private.jwk.json (keep secret) and jwks.json (public, register or publish this); kid " + key.getKeyID());
        return 0;
    }

    private static int export(Map<String, String> o, PrintStream out) {
        URI fhirUrl = URI.create(required(o, "fhir-url"));
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        BackendAuth auth = null;
        if (o.containsKey("client-id")) {
            URI tokenUrl = o.containsKey("token-url") ? URI.create(o.get("token-url")) : BackendAuth.discoverTokenUrl(fhirUrl, http);
            auth = new BackendAuth(o.get("client-id"), tokenUrl,
                    ClientKeys.load(Path.of(required(o, "key"))), o.getOrDefault("scope", "system/*.rs"), http, Clock.systemUTC());
        }
        Exporter exporter = new Exporter(new BulkExportClient(fhirUrl, auth, http, out::println), out::println);
        Thread cancelOnExit = new Thread(exporter::cancelActive);
        Runtime.getRuntime().addShutdownHook(cancelOnExit);
        Exporter.Result result;
        try {
            result = exporter.run(BulkExportClient.typesOf(o.get("type")), Path.of(required(o, "out")),
                    Duration.ofMinutes(Long.parseLong(o.getOrDefault("max-wait-minutes", "30"))),
                    Long.parseLong(o.getOrDefault("max-bytes", Long.toString(DEFAULT_MAX_BYTES))));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("--max-wait-minutes and --max-bytes must be integers");
        }
        Runtime.getRuntime().removeShutdownHook(cancelOnExit);
        result.errors().forEach(e -> e.outcomeMessages().forEach(m -> out.println("Server reported: " + m)));
        out.println(result.ok() ? "Done." : "Finished with server-reported errors or verification problems.");
        return result.ok() ? 0 : 3;
    }

    private static Map<String, String> options(String[] args) {
        Map<String, String> options = new HashMap<>();
        for (int i = 1; i < args.length; i += 2) {
            if (!args[i].startsWith("--") || i + 1 >= args.length) {
                throw new IllegalArgumentException("bad argument " + args[i]);
            }
            options.put(args[i].substring(2), args[i + 1]);
        }
        return options;
    }

    private static String required(Map<String, String> o, String name) {
        String value = o.get(name);
        if (value == null) {
            throw new IllegalArgumentException("missing --" + name);
        }
        return value;
    }

    private static int usage(PrintStream err, String problem) {
        err.println(problem + "\n" + USAGE);
        return 2;
    }
}
