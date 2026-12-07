package de.ibourk.fhir.bulk;

import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.factories.DefaultJWSVerifierFactory;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;
import java.io.ByteArrayOutputStream;

/**
 * A local authorization server and bulk data server on one JDK HttpServer. The token endpoint validates the client
 * assertion the way the SMART profile says (signature via the client's JWKS URL, kid, typ, iss = sub = client_id,
 * aud = token URL, exp within five minutes, jti never seen before). Test keys only.
 */
final class MockServer implements AutoCloseable {

    static final String CLIENT_ID = "test-client";

    record Reply(int status, Map<String, String> headers, byte[] body) {
        static Reply of(int status, String body, String... headers) {
            Map<String, String> h = new HashMap<>();
            for (int i = 0; i < headers.length; i += 2) {
                h.put(headers[i], headers[i + 1]);
            }
            return new Reply(status, h, body.getBytes(StandardCharsets.UTF_8));
        }
    }

    record Seen(String method, String path, String query, Map<String, String> headers) {
        String header(String name) {
            return headers.get(name.toLowerCase());
        }
    }

    private final HttpServer server;
    final String base;
    final List<Seen> seen = Collections.synchronizedList(new ArrayList<>());
    final Set<String> validTokens = Collections.synchronizedSet(new HashSet<>());
    final Set<String> usedJti = new HashSet<>();
    final AtomicInteger tokensIssued = new AtomicInteger();
    final Map<String, String> lastTokenForm = new HashMap<>();
    final Map<String, Reply> files = new HashMap<>();
    final Deque<Reply> statusReplies = new ArrayDeque<>();
    volatile JWKSet registeredKeys;
    volatile int expiresIn = 300;
    volatile boolean requireToken = true;
    private volatile boolean deleted;
    volatile Reply kickOffReply;

    MockServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        base = "http://localhost:" + server.getAddress().getPort();
        kickOffReply = Reply.of(202, "", "Content-Location", base + "/status/1");
        server.createContext("/client-jwks", ex -> send(ex, Reply.of(200, registeredKeys.toString(), "Content-Type", "application/json")));
        server.createContext("/fhir/.well-known/smart-configuration", ex ->
                send(ex, Reply.of(200, "{\"token_endpoint\":\"" + base + "/token\"}", "Content-Type", "application/json")));
        server.createContext("/token", this::token);
        server.createContext("/fhir/$export", ex -> guarded(ex, e -> send(e, kickOffReply)));
        server.createContext("/status/1", ex -> guarded(ex, this::status));
        server.createContext("/files/", ex -> guarded(ex, this::file));
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
    }

    URI fhir() {
        return URI.create(base + "/fhir");
    }

    URI tokenUrl() {
        return URI.create(base + "/token");
    }

    void register(JWK privateKey) {
        registeredKeys = new JWKSet(privateKey.toPublicJWK());
    }

    String fileUrl(String name) {
        return base + "/files/" + name;
    }

    static Reply gzip(String text) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(bytes)) {
            gz.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return new Reply(200, Map.of("Content-Encoding", "gzip", "Content-Type", "application/fhir+ndjson"), bytes.toByteArray());
    }

    static String manifest(boolean requiresToken, String output, String error) {
        return """
                {"transactionTime":"2026-01-01T00:00:00Z","request":"x","requiresAccessToken":%s,"output":[%s],"error":[%s]}"""
                .formatted(requiresToken, output, error);
    }

    long count(String method) {
        synchronized (seen) {
            return seen.stream().filter(s -> s.method().equals(method)).count();
        }
    }

    private void token(HttpExchange ex) throws IOException {
        record(ex);
        Map<String, String> form = new HashMap<>();
        for (String pair : new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).split("&")) {
            String[] kv = pair.split("=", 2);
            form.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        lastTokenForm.putAll(form);
        String problem = validate(form, ex.getRequestHeaders().getFirst("Content-Type"));
        if (problem != null) {
            send(ex, Reply.of(401, "{\"error\":\"invalid_client\",\"error_description\":\"" + problem + "\"}"));
            return;
        }
        String token = UUID.randomUUID().toString();
        validTokens.add(token);
        tokensIssued.incrementAndGet();
        send(ex, Reply.of(200, "{\"access_token\":\"" + token + "\",\"token_type\":\"bearer\",\"expires_in\":" + expiresIn
                + ",\"scope\":\"" + form.get("scope") + "\"}", "Content-Type", "application/json"));
    }

    private synchronized String validate(Map<String, String> form, String contentType) {
        try {
            if (!"application/x-www-form-urlencoded".equals(contentType)) return "content type";
            if (!"client_credentials".equals(form.get("grant_type"))) return "grant_type";
            if (!BackendAuth.ASSERTION_TYPE.equals(form.get("client_assertion_type"))) return "client_assertion_type";
            if (form.get("scope") == null) return "scope";
            SignedJWT jwt = SignedJWT.parse(form.get("client_assertion"));
            if (!"JWT".equals(jwt.getHeader().getType().getType())) return "typ";
            if (jwt.getHeader().getKeyID() == null) return "kid";
            JWK key = JWKSet.load(URI.create(base + "/client-jwks").toURL()).getKeyByKeyId(jwt.getHeader().getKeyID());
            if (key == null) return "unknown kid";
            JWSVerifier verifier = new DefaultJWSVerifierFactory().createJWSVerifier(jwt.getHeader(), toPublic(key));
            if (!jwt.verify(verifier)) return "signature";
            if (!"RS384".equals(jwt.getHeader().getAlgorithm().getName()) && !"ES384".equals(jwt.getHeader().getAlgorithm().getName())) return "alg";
            JWTClaimsSet c = jwt.getJWTClaimsSet();
            if (!CLIENT_ID.equals(c.getIssuer()) || !CLIENT_ID.equals(c.getSubject())) return "iss/sub";
            if (c.getAudience().size() != 1 || !c.getAudience().get(0).equals(tokenUrl().toString())) return "aud";
            Date exp = c.getExpirationTime();
            if (exp == null) return "exp";
            long ahead = exp.getTime() - System.currentTimeMillis();
            if (ahead <= 0 || ahead > 5 * 60 * 1000) return "exp";
            if (c.getJWTID() == null || !usedJti.add(c.getJWTID())) return "jti";
            return null;
        } catch (Exception e) {
            return "assertion: " + e.getMessage().replace('"', '\'');
        }
    }

    private static java.security.Key toPublic(JWK key) throws Exception {
        return key instanceof com.nimbusds.jose.jwk.RSAKey r ? r.toPublicKey() : ((com.nimbusds.jose.jwk.ECKey) key).toPublicKey();
    }

    private void status(HttpExchange ex) throws IOException {
        if (ex.getRequestMethod().equals("DELETE")) {
            deleted = true;
            send(ex, Reply.of(202, ""));
        } else if (deleted) {
            send(ex, Reply.of(404, "{\"resourceType\":\"OperationOutcome\",\"issue\":[{\"severity\":\"error\",\"code\":\"not-found\"}]}"));
        } else {
            synchronized (statusReplies) {
                send(ex, statusReplies.size() > 1 ? statusReplies.poll() : statusReplies.peek());
            }
        }
    }

    private void file(HttpExchange ex) throws IOException {
        Reply reply = files.get(ex.getRequestURI().getPath().substring("/files/".length()));
        send(ex, reply == null ? Reply.of(404, "") : reply);
    }

    private interface Handler {
        void handle(HttpExchange ex) throws IOException;
    }

    /** Records the request and enforces the bearer token like a protected resource server. */
    private void guarded(HttpExchange ex, Handler next) throws IOException {
        record(ex);
        String authorization = ex.getRequestHeaders().getFirst("Authorization");
        if (requireToken && authorization != null && !validTokens.contains(authorization.replace("Bearer ", ""))) {
            send(ex, Reply.of(401, "{\"resourceType\":\"OperationOutcome\",\"issue\":[{\"severity\":\"error\",\"code\":\"security\",\"diagnostics\":\"invalid_token\"}]}"));
        } else if (requireToken && authorization == null && !ex.getRequestURI().getPath().startsWith("/files/open")) {
            send(ex, Reply.of(401, "{}"));
        } else {
            next.handle(ex);
        }
    }

    private void record(HttpExchange ex) {
        Map<String, String> headers = new HashMap<>();
        ex.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(), String.join(",", v)));
        seen.add(new Seen(ex.getRequestMethod(), ex.getRequestURI().getPath(), ex.getRequestURI().getRawQuery(), headers));
    }

    private static void send(HttpExchange ex, Reply reply) throws IOException {
        reply.headers().forEach((k, v) -> ex.getResponseHeaders().add(k, v));
        ex.sendResponseHeaders(reply.status(), reply.body().length == 0 ? -1 : reply.body().length);
        if (reply.body().length > 0) {
            ex.getResponseBody().write(reply.body());
        }
        ex.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
