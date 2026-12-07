package de.ibourk.fhir.bulk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWK;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import de.ibourk.fhir.bulk.MockServer.Reply;

class ExporterTest {

    private static final String PATIENTS = "{\"resourceType\":\"Patient\",\"id\":\"1\"}\n{\"resourceType\":\"Patient\",\"id\":\"2\"}\n";
    private static final String OUTCOME = "{\"resourceType\":\"OperationOutcome\",\"issue\":[{\"severity\":\"error\",\"code\":\"processing\",\"diagnostics\":\"Claim export failed\"}]}\n";

    @TempDir
    Path out;
    private MockServer server;
    private final HttpClient http = HttpClient.newHttpClient();
    private final List<String> log = new ArrayList<>();

    @BeforeEach
    void start() throws Exception {
        server = new MockServer();
        JWK key = ClientKeys.generate(JWSAlgorithm.ES384);
        server.register(key);
        server.files.put("p1", Reply.of(200, PATIENTS, "Content-Type", "application/fhir+ndjson"));
        server.files.put("open-p1", Reply.of(200, PATIENTS, "Content-Type", "application/fhir+ndjson"));
        auth = new BackendAuth(MockServer.CLIENT_ID, server.tokenUrl(), key, "system/*.rs", http, Clock.systemUTC());
    }

    private BackendAuth auth;

    @AfterEach
    void stop() {
        server.close();
    }

    private Exporter exporter() {
        return new Exporter(new BulkExportClient(server.fhir(), auth, http, log::add), log::add);
    }

    private Exporter.Result run() {
        return exporter().run(List.of("Patient"), out, Duration.ofSeconds(20), 1 << 20);
    }

    private void completeWith(String manifest) {
        server.statusReplies.add(Reply.of(200, manifest, "Content-Type", "application/json"));
    }

    private String patientEntry(String name) {
        return "{\"type\":\"Patient\",\"url\":\"" + server.fileUrl(name) + "\",\"count\":2}";
    }

    @Test
    void full_flow_kicks_off_polls_downloads_verifies_and_releases_the_job() throws Exception {
        server.statusReplies.add(Reply.of(202, "", "Retry-After", "0", "X-Progress", "50% complete"));
        completeWith(MockServer.manifest(true, patientEntry("p1"), ""));

        Exporter.Result result = run();

        assertTrue(result.ok());
        assertEquals(2, result.output().get(0).resources());
        assertEquals(PATIENTS, Files.readString(out.resolve("001.Patient.ndjson")));
        MockServer.Seen kickOff = server.seen.stream().filter(s -> s.path().equals("/fhir/$export")).findFirst().orElseThrow();
        assertEquals("respond-async", kickOff.header("Prefer"));
        assertEquals("application/fhir+json", kickOff.header("Accept"));
        assertEquals("_outputFormat=application%2Ffhir%2Bndjson&_type=Patient", kickOff.query());
        assertTrue(kickOff.header("Authorization").startsWith("Bearer "));
        assertTrue(server.seen.stream().filter(s -> s.path().startsWith("/files/")).allMatch(s -> s.header("Authorization") != null));
        assertEquals(1, server.count("DELETE"));
        assertTrue(log.contains("Progress: 50% complete"));
    }

    @Test
    void files_that_do_not_require_a_token_are_fetched_without_one() {
        completeWith(MockServer.manifest(false, patientEntry("open-p1"), ""));

        run();

        MockServer.Seen download = server.seen.stream().filter(s -> s.path().equals("/files/open-p1")).findFirst().orElseThrow();
        assertNull(download.header("Authorization"));
        assertEquals("gzip", download.header("Accept-Encoding"));
    }

    @Test
    void access_token_is_never_sent_to_another_origin() {
        String foreign = "{\"type\":\"Patient\",\"url\":\"http://127.0.0.1:" + server.base.substring(server.base.lastIndexOf(':') + 1)
                + "/files/p1\",\"count\":2}";
        completeWith(MockServer.manifest(true, foreign, ""));

        BulkException e = assertThrows(BulkException.class, this::run);

        assertTrue(e.getMessage().contains("Refusing to send the access token"), e.getMessage());
        assertTrue(server.seen.stream().noneMatch(s -> s.path().startsWith("/files/")));
    }

    @Test
    void expired_token_during_polling_is_renewed_and_the_request_repeated() {
        server.statusReplies.add(Reply.of(202, "", "Retry-After", "0"));
        completeWith(MockServer.manifest(true, patientEntry("p1"), ""));
        BulkExportClient client = new BulkExportClient(server.fhir(), auth, http, log::add);
        var status = client.kickOff(List.of());
        server.validTokens.clear(); // the server expires the token between kick-off and the first poll

        Manifest manifest = client.awaitManifest(status, Duration.ofSeconds(20));

        assertEquals(1, manifest.output().size());
        assertEquals(2, server.tokensIssued.get());
    }

    @Test
    void transient_errors_are_retried_using_retry_after() {
        server.statusReplies.add(Reply.of(429, "", "Retry-After", "0"));
        server.statusReplies.add(Reply.of(503, "", "Retry-After", "0"));
        server.statusReplies.add(Reply.of(500, "{\"resourceType\":\"OperationOutcome\",\"issue\":[{\"severity\":\"error\",\"code\":\"transient\"}]}", "Retry-After", "0"));
        completeWith(MockServer.manifest(true, patientEntry("p1"), ""));

        assertTrue(run().ok());
    }

    @Test
    void failed_export_surfaces_the_operation_outcome() {
        server.statusReplies.add(Reply.of(500, "{\"resourceType\":\"OperationOutcome\",\"issue\":[{\"severity\":\"error\",\"code\":\"exception\",\"diagnostics\":\"Disk full\"}]}"));

        BulkException e = assertThrows(BulkException.class, this::run);

        assertTrue(e.getMessage().contains("HTTP 500") && e.getMessage().contains("Disk full"), e.getMessage());
    }

    @Test
    void error_files_are_downloaded_and_make_the_result_not_ok() throws Exception {
        server.files.put("e1", Reply.of(200, OUTCOME, "Content-Type", "application/fhir+ndjson"));
        completeWith(MockServer.manifest(true, patientEntry("p1"),
                "{\"type\":\"OperationOutcome\",\"url\":\"" + server.fileUrl("e1") + "\",\"count\":100}"));

        Exporter.Result result = run();

        assertFalse(result.ok());
        assertTrue(result.errors().get(0).problems().isEmpty(), "error-file counts are not checked");
        assertEquals("ERROR: Claim export failed", result.errors().get(0).outcomeMessages().get(0));
        assertTrue(Files.exists(out.resolve("errors/001.OperationOutcome.ndjson")));
    }

    @Test
    void gzip_encoded_files_are_decompressed() throws Exception {
        server.files.put("p1", MockServer.gzip(PATIENTS));
        completeWith(MockServer.manifest(true, patientEntry("p1"), ""));

        run();

        assertEquals(PATIENTS, Files.readString(out.resolve("001.Patient.ndjson")));
    }

    @Test
    void file_larger_than_the_limit_is_aborted_and_leaves_no_partial_file() {
        completeWith(MockServer.manifest(true, patientEntry("p1"), ""));

        BulkException e = assertThrows(BulkException.class,
                () -> exporter().run(List.of(), out, Duration.ofSeconds(20), 10));

        assertTrue(e.getMessage().contains("size limit"));
        assertFalse(Files.exists(out.resolve("001.Patient.ndjson")));
        assertFalse(Files.exists(out.resolve("001.Patient.ndjson.part")));
    }

    @Test
    void file_that_fails_verification_makes_the_result_not_ok() {
        server.files.put("p1", Reply.of(200, "{\"resourceType\":\"Patient\"}\n", "Content-Type", "application/fhir+ndjson"));
        completeWith(MockServer.manifest(true, patientEntry("p1"), "")); // announces 2, file holds 1

        assertFalse(run().ok());
    }

    @Test
    void export_that_outlasts_max_wait_is_cancelled_on_the_server() {
        server.statusReplies.add(Reply.of(202, "", "Retry-After", "5"));
        BulkExportClient client = new BulkExportClient(server.fhir(), auth, http, log::add);
        var status = client.kickOff(List.of());

        BulkException e = assertThrows(BulkException.class, () -> client.awaitManifest(status, Duration.ofSeconds(1)));

        assertTrue(e.getMessage().contains("cancelled"));
        assertEquals(1, server.count("DELETE"));
    }

    @Test
    void cancel_of_a_running_export_makes_the_status_url_answer_404() {
        server.statusReplies.add(Reply.of(202, "", "Retry-After", "0"));
        BulkExportClient client = new BulkExportClient(server.fhir(), auth, http, log::add);
        var status = client.kickOff(List.of());

        client.cancel(status);

        BulkException e = assertThrows(BulkException.class, () -> client.awaitManifest(status, Duration.ofSeconds(5)));
        assertTrue(e.getMessage().contains("HTTP 404"), e.getMessage());
    }

    @Test
    void kick_off_without_content_location_or_with_an_error_status_fails() {
        BulkExportClient client = new BulkExportClient(server.fhir(), auth, http, log::add);
        server.kickOffReply = Reply.of(202, "");
        assertTrue(assertThrows(BulkException.class, () -> client.kickOff(List.of())).getMessage().contains("Content-Location"));

        server.kickOffReply = Reply.of(400, "{\"resourceType\":\"OperationOutcome\",\"issue\":[{\"severity\":\"error\",\"code\":\"invalid\",\"diagnostics\":\"Unsupported _type\"}]}");
        assertTrue(assertThrows(BulkException.class, () -> client.kickOff(List.of())).getMessage().contains("Unsupported _type"));
    }

    @Test
    void unauthenticated_export_against_an_open_server_sends_no_authorization_header() {
        server.requireToken = false;
        completeWith(MockServer.manifest(true, patientEntry("p1"), ""));
        auth = null;

        assertTrue(run().ok());
        assertTrue(server.seen.stream().allMatch(s -> s.header("Authorization") == null));
    }

    @Test
    void retry_after_accepts_seconds_and_http_dates() {
        assertEquals(Duration.ofSeconds(120), BulkExportClient.parseRetryAfter("120").orElseThrow());
        assertEquals(Duration.ZERO, BulkExportClient.parseRetryAfter("Fri, 31 Dec 1999 23:59:59 GMT").orElseThrow());
        assertTrue(BulkExportClient.parseRetryAfter("soon").isEmpty());
    }
}
