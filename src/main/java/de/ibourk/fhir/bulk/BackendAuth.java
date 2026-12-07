package de.ibourk.fhir.bulk;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.factories.DefaultJWSSignerFactory;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * SMART Backend Services: OAuth 2.0 client_credentials with a signed JWT client_assertion. Each token request gets
 * a fresh one-time assertion (new jti, short exp); the access token is cached until shortly before it expires.
 */
public final class BackendAuth {

    static final String ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";
    /** The profile allows at most five minutes; one minute is plenty for a single request. */
    static final Duration ASSERTION_LIFETIME = Duration.ofMinutes(1);
    private static final Duration REFRESH_MARGIN = Duration.ofSeconds(30);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final String clientId;
    private final URI tokenUrl;
    private final JWK key;
    private final String scope;
    private final HttpClient http;
    private final Clock clock;
    private String token;
    private Instant tokenExpiry = Instant.MIN;

    public BackendAuth(String clientId, URI tokenUrl, JWK key, String scope, HttpClient http, Clock clock) {
        this.clientId = clientId;
        this.tokenUrl = tokenUrl;
        this.key = key;
        this.scope = scope;
        this.http = http;
        this.clock = clock;
    }

    /** The token_endpoint from {fhirBase}/.well-known/smart-configuration. */
    public static URI discoverTokenUrl(URI fhirBase, HttpClient http) {
        String base = fhirBase.toString().replaceAll("/+$", "");
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/.well-known/smart-configuration"))
                .timeout(Duration.ofSeconds(30)).header("Accept", "application/json").GET().build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            JsonNode endpoint = response.statusCode() == 200 ? JSON.readTree(response.body()).path("token_endpoint") : null;
            if (endpoint == null || !endpoint.isString()) {
                throw new BulkException("No token_endpoint in the server's smart-configuration (HTTP " + response.statusCode() + ")");
            }
            return URI.create(endpoint.asText());
        } catch (IOException e) {
            throw new BulkException("SMART configuration discovery failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BulkException("Interrupted during discovery", e);
        }
    }

    /** The signed authentication JWT of SMART's client-confidential-asymmetric profile. */
    String clientAssertion() {
        Instant now = clock.instant();
        try {
            JWSHeader header = new JWSHeader.Builder(ClientKeys.algorithmFor(key))
                    .type(JOSEObjectType.JWT).keyID(key.getKeyID()).build();
            JWTClaimsSet claims = new JWTClaimsSet.Builder()
                    .issuer(clientId).subject(clientId).audience(tokenUrl.toString())
                    .expirationTime(Date.from(now.plus(ASSERTION_LIFETIME)))
                    .jwtID(UUID.randomUUID().toString()).build();
            SignedJWT jwt = new SignedJWT(header, claims);
            JWSSigner signer = new DefaultJWSSignerFactory().createJWSSigner(key, header.getAlgorithm());
            jwt.sign(signer);
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new BulkException("Cannot sign the client assertion: " + e.getMessage(), e);
        }
    }

    public synchronized String accessToken() {
        if (token == null || !clock.instant().isBefore(tokenExpiry.minus(REFRESH_MARGIN))) {
            requestToken();
        }
        return token;
    }

    /** Called after a 401: the server no longer accepts the cached token. */
    public synchronized void invalidate() {
        token = null;
    }

    private void requestToken() {
        String form = Map.of(
                "grant_type", "client_credentials",
                "scope", scope,
                "client_assertion_type", ASSERTION_TYPE,
                "client_assertion", clientAssertion()).entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        HttpRequest request = HttpRequest.newBuilder(tokenUrl).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            JsonNode body = JSON.readTree(response.body().isBlank() ? "{}" : response.body());
            if (response.statusCode() != 200) {
                throw new BulkException("Token request failed: HTTP " + response.statusCode() + " "
                        + body.path("error").asText("") + " " + body.path("error_description").asText(""));
            }
            if (!body.hasNonNull("access_token") || !"bearer".equalsIgnoreCase(body.path("token_type").asText())) {
                throw new BulkException("Token response lacks access_token or token_type=bearer");
            }
            token = body.get("access_token").asText();
            tokenExpiry = clock.instant().plusSeconds(body.path("expires_in").asLong(0));
        } catch (IOException e) {
            throw new BulkException("Token request failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BulkException("Interrupted while requesting a token", e);
        }
    }
}
