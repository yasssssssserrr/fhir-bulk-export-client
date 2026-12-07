package de.ibourk.fhir.bulk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nimbusds.jose.jwk.JWKSet;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import de.ibourk.fhir.bulk.MockServer.Reply;

class CliTest {

    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

    @TempDir
    Path dir;

    private int run(String... args) {
        return Cli.run(args, new PrintStream(outBytes), new PrintStream(errBytes));
    }

    @Test
    void keygen_then_export_runs_end_to_end_against_the_mock_servers() throws Exception {
        assertEquals(0, run("keygen", "--out", dir.resolve("keys").toString(), "--alg", "RS384"));
        try (MockServer server = new MockServer()) {
            server.registeredKeys = JWKSet.parse(Files.readString(dir.resolve("keys/jwks.json")));
            server.files.put("p1", Reply.of(200, "{\"resourceType\":\"Patient\"}\n"));
            server.statusReplies.add(Reply.of(200, MockServer.manifest(true,
                    "{\"type\":\"Patient\",\"url\":\"" + server.fileUrl("p1") + "\",\"count\":1}", "")));

            // no --token-url: it is discovered from .well-known/smart-configuration
            int exit = run("export", "--fhir-url", server.fhir().toString(),
                    "--client-id", MockServer.CLIENT_ID, "--key", dir.resolve("keys/private.jwk.json").toString(),
                    "--type", "Patient", "--out", dir.resolve("out").toString());

            assertEquals(0, exit, errBytes + outBytes.toString());
            assertTrue(Files.exists(dir.resolve("out/001.Patient.ndjson")));
        }
    }

    @Test
    void server_reported_errors_give_exit_code_3() throws Exception {
        run("keygen", "--out", dir.resolve("keys").toString());
        try (MockServer server = new MockServer()) {
            server.registeredKeys = JWKSet.parse(Files.readString(dir.resolve("keys/jwks.json")));
            server.files.put("e1", Reply.of(200, "{\"resourceType\":\"OperationOutcome\",\"issue\":[{\"severity\":\"error\",\"code\":\"processing\",\"diagnostics\":\"partial\"}]}\n"));
            server.statusReplies.add(Reply.of(200, MockServer.manifest(true, "",
                    "{\"type\":\"OperationOutcome\",\"url\":\"" + server.fileUrl("e1") + "\"}")));

            int exit = run("export", "--fhir-url", server.fhir().toString(), "--token-url", server.tokenUrl().toString(),
                    "--client-id", MockServer.CLIENT_ID, "--key", dir.resolve("keys/private.jwk.json").toString(),
                    "--out", dir.resolve("out").toString());

            assertEquals(3, exit);
            assertTrue(outBytes.toString().contains("Server reported: ERROR: partial"));
        }
    }

    @Test
    void rejected_client_gives_exit_code_1_with_the_oauth_error() throws Exception {
        run("keygen", "--out", dir.resolve("keys").toString());
        try (MockServer server = new MockServer()) {
            server.registeredKeys = new JWKSet(); // client not registered

            int exit = run("export", "--fhir-url", server.fhir().toString(), "--token-url", server.tokenUrl().toString(),
                    "--client-id", MockServer.CLIENT_ID, "--key", dir.resolve("keys/private.jwk.json").toString(),
                    "--out", dir.resolve("out").toString());

            assertEquals(1, exit);
            assertTrue(errBytes.toString().contains("invalid_client"));
        }
    }

    @Test
    void usage_errors_give_exit_code_2() {
        assertEquals(2, run());
        assertEquals(2, run("frobnicate"));
        assertEquals(2, run("export", "--out", "x"));
        assertEquals(2, run("export", "--fhir-url"));
    }
}
