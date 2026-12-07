package de.ibourk.fhir.bulk;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;

/**
 * FHIR Bulk Data Access: system-level {@code $export} kick-off, status polling, manifest, NDJSON download, cancel.
 * Authorization is optional (a server may run open); with a {@link BackendAuth} every request except downloads from
 * a manifest that says {@code requiresAccessToken=false} carries a bearer token.
 */
public final class BulkExportClient {

    static final String NDJSON = "application/fhir+ndjson";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration DEFAULT_POLL = Duration.ofSeconds(2);
    private static final Duration MAX_POLL = Duration.ofSeconds(30);
    private static final int MAX_TRANSIENT_RETRIES = 5;
    /** OperationOutcome issue codes from the FHIR issue-type "transient" group that mean "try again later". */
    private static final Set<String> TRANSIENT_CODES = Set.of("transient", "timeout", "throttled", "lock-error", "no-store");

    private final URI fhirBase;
    private final BackendAuth auth;
    private final HttpClient http;
    private final Consumer<String> log;

    public BulkExportClient(URI fhirBase, BackendAuth auth, HttpClient http, Consumer<String> log) {
        String base = fhirBase.toString();
        this.fhirBase = URI.create(base.endsWith("/") ? base.substring(0, base.length() - 1) : base);
        this.auth = auth;
        this.http = http;
        this.log = log;
    }

    /** Kick-off. Returns the absolute status (polling) URL from the Content-Location header. */
    public URI kickOff(Collection<String> resourceTypes) {
        StringBuilder url = new StringBuilder(fhirBase + "/$export?_outputFormat=" + enc(NDJSON));
        if (!resourceTypes.isEmpty()) {
            url.append("&_type=").append(enc(String.join(",", resourceTypes)));
        }
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url.toString())).timeout(REQUEST_TIMEOUT)
                .header("Accept", "application/fhir+json").header("Prefer", "respond-async").GET();
        HttpResponse<InputStream> response = send(request, true);
        try (InputStream body = response.body()) {
            if (response.statusCode() != 202) {
                throw failure("Kick-off", response.statusCode(), text(body));
            }
        } catch (IOException e) {
            throw new BulkException("Kick-off failed: " + e.getMessage(), e);
        }
        String location = response.headers().firstValue("Content-Location")
                .orElseThrow(() -> new BulkException("Kick-off answered 202 without Content-Location"));
        URI status = fhirBase.resolve(location);
        log.accept("Export accepted, status URL " + status);
        return status;
    }

    /**
     * Polls until the export completes, honouring Retry-After (seconds or HTTP-date), falling back to exponential
     * back-off. Gives up after {@code maxWait}: the export is cancelled on the server and an exception thrown.
     */
    public Manifest awaitManifest(URI status, Duration maxWait) {
        long deadline = System.nanoTime() + maxWait.toNanos();
        Duration fallback = DEFAULT_POLL;
        int transientFailures = 0;
        while (true) {
            HttpRequest.Builder request = HttpRequest.newBuilder(status).timeout(REQUEST_TIMEOUT)
                    .header("Accept", "application/json").GET();
            HttpResponse<InputStream> response = send(request, true);
            int code = response.statusCode();
            Optional<Duration> retryAfter = retryAfter(response);
            try (InputStream body = response.body()) {
                if (code == 200) {
                    return Manifest.parse(JSON.readTree(body));
                }
                if (code == 202) {
                    transientFailures = 0;
                    response.headers().firstValue("X-Progress").ifPresent(p -> log.accept("Progress: " + p));
                } else {
                    String error = text(body);
                    if (!isTransient(code, error)) {
                        throw failure("Export", code, error);
                    }
                    if (++transientFailures > MAX_TRANSIENT_RETRIES) {
                        throw new BulkException("Status polling kept failing transiently (last HTTP " + code + ")");
                    }
                    log.accept("Transient status error HTTP " + code + ", will retry");
                }
            } catch (IOException e) {
                throw new BulkException("Cannot read status response: " + e.getMessage(), e);
            }
            Duration wait = retryAfter.orElse(fallback);
            fallback = fallback.multipliedBy(2).compareTo(MAX_POLL) > 0 ? MAX_POLL : fallback.multipliedBy(2);
            if (System.nanoTime() + wait.toNanos() > deadline) {
                cancel(status);
                throw new BulkException("Export not finished after " + maxWait.toSeconds() + " s; cancelled it on the server");
            }
            sleep(wait);
        }
    }

    /** DELETE on the status URL: cancels a running export, or tells the server it may remove finished files. */
    public void cancel(URI status) {
        HttpResponse<InputStream> response = send(HttpRequest.newBuilder(status).timeout(REQUEST_TIMEOUT)
                .header("Accept", "application/fhir+json").DELETE(), true);
        try (InputStream body = response.body()) {
            body.readAllBytes();
        } catch (IOException ignored) {
            // the status code is all that matters here
        }
        if (response.statusCode() / 100 != 2) {
            log.accept("DELETE on status URL answered HTTP " + response.statusCode());
        } else {
            log.accept("DELETE on status URL accepted (HTTP " + response.statusCode() + ")");
        }
    }

    /**
     * Streams one manifest file to {@code target}. The bearer token is only sent when the manifest says
     * requiresAccessToken=true, and only to the origin of the FHIR base URL.
     */
    public long download(Manifest manifest, Manifest.Entry entry, Path target, long maxBytes) {
        URI url = URI.create(entry.url());
        boolean withToken = manifest.requiresAccessToken() && auth != null;
        if (withToken && !sameOrigin(url, fhirBase)) {
            throw new BulkException("Refusing to send the access token to " + url.getAuthority()
                    + ": the file is not on the FHIR server's origin");
        }
        HttpRequest.Builder request = HttpRequest.newBuilder(url).timeout(REQUEST_TIMEOUT)
                .header("Accept", NDJSON).header("Accept-Encoding", "gzip").GET();
        HttpResponse<InputStream> response = send(request, withToken);
        try (InputStream raw = response.body()) {
            if (response.statusCode() != 200) {
                throw failure("Download of " + url, response.statusCode(), text(raw));
            }
            boolean gzip = response.headers().firstValue("Content-Encoding").map("gzip"::equalsIgnoreCase).orElse(false);
            try (InputStream in = gzip ? new GZIPInputStream(raw) : raw) {
                return copyBounded(in, target, maxBytes);
            }
        } catch (IOException e) {
            throw new BulkException("Download of " + url + " failed: " + e.getMessage(), e);
        }
    }

    private static long copyBounded(InputStream in, Path target, long maxBytes) throws IOException {
        Path part = target.resolveSibling(target.getFileName() + ".part");
        long total = 0;
        try (var out = Files.newOutputStream(part)) {
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = in.read(buffer)) > 0) {
                total += n;
                if (total > maxBytes) {
                    throw new BulkException("File exceeds the size limit of " + maxBytes + " bytes; aborted");
                }
                out.write(buffer, 0, n);
            }
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(part);
            throw e;
        }
        Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
        return total;
    }

    /** Sends the request; on 401 with a token, drops the cached token, fetches a new one and retries once. */
    private HttpResponse<InputStream> send(HttpRequest.Builder request, boolean withToken) {
        boolean authorize = withToken && auth != null;
        for (int attempt = 0; ; attempt++) {
            if (authorize) {
                request.setHeader("Authorization", "Bearer " + auth.accessToken());
            }
            HttpResponse<InputStream> response;
            try {
                response = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            } catch (IOException e) {
                throw new BulkException("HTTP request failed: " + e.getMessage(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new BulkException("Interrupted", e);
            }
            if (response.statusCode() == 401 && authorize && attempt == 0) {
                closeQuietly(response.body());
                log.accept("401 from server, requesting a new access token");
                auth.invalidate();
                continue;
            }
            return response;
        }
    }

    private static String text(InputStream body) throws IOException {
        return new String(body.readNBytes(64 * 1024), StandardCharsets.UTF_8);
    }

    private boolean isTransient(int code, String body) {
        if (code == 429 || code == 503) {
            return true;
        }
        if (code < 500) {
            return false;
        }
        JsonNode outcome;
        try {
            outcome = JSON.readTree(body);
        } catch (RuntimeException notJson) {
            return false;
        }
        JsonNode issues = outcome.path("issue");
        if (!"OperationOutcome".equals(outcome.path("resourceType").asText()) || !issues.isArray() || issues.isEmpty()) {
            return false;
        }
        for (JsonNode issue : issues) {
            if (!TRANSIENT_CODES.contains(issue.path("code").asText())) {
                return false;
            }
        }
        return true;
    }

    /** The status code plus the first OperationOutcome diagnostics, or the start of the body if it is not one. */
    private BulkException failure(String what, int code, String body) {
        String detail = body.strip();
        try {
            JsonNode issue = JSON.readTree(body).path("issue").path(0);
            detail = issue.has("diagnostics") ? issue.get("diagnostics").asText() : detail;
        } catch (RuntimeException notJson) {
            // keep the raw text
        }
        detail = detail.length() > 300 ? detail.substring(0, 300) : detail;
        return new BulkException(what + " failed: HTTP " + code + (detail.isEmpty() ? "" : " - " + detail));
    }

    static Optional<Duration> retryAfter(HttpResponse<?> response) {
        return response.headers().firstValue("Retry-After").flatMap(BulkExportClient::parseRetryAfter);
    }

    /** Delay in seconds or an HTTP-date, per RFC 9110. */
    static Optional<Duration> parseRetryAfter(String header) {
        return Optional.of(header.strip()).flatMap(v -> {
            try {
                return Optional.of(Duration.ofSeconds(Long.parseLong(v)));
            } catch (NumberFormatException notSeconds) {
                try {
                    Duration d = Duration.between(ZonedDateTime.now(), ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME));
                    return Optional.of(d.isNegative() ? Duration.ZERO : d);
                } catch (RuntimeException notDate) {
                    return Optional.empty();
                }
            }
        });
    }

    private static boolean sameOrigin(URI a, URI b) {
        return a.getScheme().equalsIgnoreCase(b.getScheme()) && a.getHost().equalsIgnoreCase(b.getHost())
                && port(a) == port(b);
    }

    private static int port(URI u) {
        return u.getPort() != -1 ? u.getPort() : "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException ignored) {
            // nothing to do
        }
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BulkException("Interrupted while waiting for the export", e);
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    static List<String> typesOf(String csv) {
        return csv == null || csv.isBlank() ? List.of() : List.of(csv.split("\\s*,\\s*"));
    }
}
