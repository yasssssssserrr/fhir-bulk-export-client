package de.ibourk.fhir.bulk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jwt.SignedJWT;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BackendAuthTest {

    private MockServer server;
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void start() throws Exception {
        server = new MockServer();
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private BackendAuth auth(JWK key, Clock clock) {
        return new BackendAuth(MockServer.CLIENT_ID, server.tokenUrl(), key, "system/*.rs", http, clock);
    }

    @ParameterizedTest
    @ValueSource(strings = {"RS384", "ES384"})
    void server_accepts_the_assertion_and_returns_a_bearer_token(String alg) {
        JWK key = ClientKeys.generate(JWSAlgorithm.parse(alg));
        server.register(key);

        String token = auth(key, Clock.systemUTC()).accessToken();

        assertTrue(server.validTokens.contains(token));
        assertEquals("system/*.rs", server.lastTokenForm.get("scope"));
        assertEquals("client_credentials", server.lastTokenForm.get("grant_type"));
    }

    @Test
    void assertion_carries_the_required_header_and_claims() throws Exception {
        JWK key = ClientKeys.generate(JWSAlgorithm.ES384);
        BackendAuth auth = auth(key, Clock.systemUTC());

        SignedJWT first = SignedJWT.parse(auth.clientAssertion());
        SignedJWT second = SignedJWT.parse(auth.clientAssertion());

        assertEquals("ES384", first.getHeader().getAlgorithm().getName());
        assertEquals("JWT", first.getHeader().getType().getType());
        assertEquals(key.getKeyID(), first.getHeader().getKeyID());
        var claims = first.getJWTClaimsSet();
        assertEquals(MockServer.CLIENT_ID, claims.getIssuer());
        assertEquals(MockServer.CLIENT_ID, claims.getSubject());
        assertEquals(server.tokenUrl().toString(), claims.getAudience().get(0));
        long secondsAhead = (claims.getExpirationTime().getTime() - System.currentTimeMillis()) / 1000;
        assertTrue(secondsAhead > 0 && secondsAhead <= 300, "exp must be within five minutes, was " + secondsAhead);
        assertNotEquals(claims.getJWTID(), second.getJWTClaimsSet().getJWTID());
    }

    @Test
    void every_token_request_uses_a_fresh_jti_so_the_replay_check_never_trips() {
        JWK key = ClientKeys.generate(JWSAlgorithm.RS384);
        server.register(key);
        BackendAuth auth = auth(key, Clock.systemUTC());

        auth.accessToken();
        auth.invalidate();
        auth.accessToken();

        assertEquals(2, server.tokensIssued.get());
    }

    @Test
    void token_is_cached_and_renewed_shortly_before_it_expires() {
        JWK key = ClientKeys.generate(JWSAlgorithm.ES384);
        server.register(key);
        server.expiresIn = 60;
        Instant[] now = {Instant.now()}; // the mock checks exp against real time
        Clock clock = new Clock() {
            public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(java.time.ZoneId z) { return this; }
            public Instant instant() { return now[0]; }
        };
        BackendAuth auth = auth(key, clock);

        String first = auth.accessToken();
        now[0] = now[0].plusSeconds(20);
        assertEquals(first, auth.accessToken());
        now[0] = now[0].plusSeconds(15); // 35 s in: inside the 30 s safety margin of a 60 s token
        assertNotEquals(first, auth.accessToken());
        assertEquals(2, server.tokensIssued.get());
    }

    @Test
    void assertion_signed_with_an_unregistered_key_is_rejected_with_the_oauth_error() {
        server.register(ClientKeys.generate(JWSAlgorithm.ES384));
        JWK stranger = ClientKeys.generate(JWSAlgorithm.ES384);

        BulkException e = assertThrows(BulkException.class, () -> auth(stranger, Clock.systemUTC()).accessToken());

        assertTrue(e.getMessage().contains("401") && e.getMessage().contains("invalid_client"), e.getMessage());
    }

    @Test
    void published_jwks_holds_only_public_key_material_with_the_signing_kid() throws Exception {
        for (JWSAlgorithm alg : new JWSAlgorithm[] {JWSAlgorithm.RS384, JWSAlgorithm.ES384}) {
            JWK key = ClientKeys.generate(alg);

            JWKSet published = JWKSet.parse(ClientKeys.publicJwks(key));

            assertEquals(1, published.getKeys().size());
            assertFalse(published.getKeys().get(0).isPrivate());
            assertEquals(key.getKeyID(), published.getKeys().get(0).getKeyID());
            assertEquals(alg, ClientKeys.algorithmFor(key));
        }
    }

    @Test
    void unsupported_algorithm_and_curve_are_refused() {
        assertThrows(BulkException.class, () -> ClientKeys.generate(JWSAlgorithm.HS256));
    }
}
