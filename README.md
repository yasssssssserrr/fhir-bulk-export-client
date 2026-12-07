# FHIR Bulk Export Client

[![CI](https://github.com/yasssssssserrr/fhir-bulk-export-client/actions/workflows/ci.yml/badge.svg)](https://github.com/yasssssssserrr/fhir-bulk-export-client/actions/workflows/ci.yml)

A service-to-service client that exports data from a FHIR server in bulk, with no user in the loop. It signs in with [SMART Backend Services](https://hl7.org/fhir/smart-app-launch/backend-services.html) (OAuth 2.0 `client_credentials` with a signed JWT `client_assertion`) and runs the system-level `$export` of the [FHIR Bulk Data Access IG](https://hl7.org/fhir/uv/bulkdata/export.html): kick-off, status polling, output manifest, NDJSON download, cancel.

It is the counterpart to the user-facing SMART apps in [smart-ckd-monitor](https://github.com/yasssssssserrr/smart-ckd-monitor): the same Nimbus JOSE+JWT and HAPI FHIR stack, but for a backend that authenticates with a key pair instead of a user login. The [architecture document](docs/ARCHITECTURE.md) describes the flow and the design decisions.

**Stack:** Java 17, Nimbus JOSE+JWT 10.11, HAPI FHIR 9 (R4), the JDK `HttpClient`. No framework.

## What it does

1. **Authorize.** Builds a one-time JWT (`iss` = `sub` = client id, `aud` = token URL, `exp` one minute ahead, fresh `jti`; header `alg` RS384 or ES384, `kid`, `typ=JWT`), signs it with the client's private key and posts it to the token endpoint with `grant_type=client_credentials`, `scope`, `client_assertion_type` and `client_assertion`. The token endpoint is read from `/.well-known/smart-configuration` unless you pass it. The access token is cached and renewed 30 seconds before it expires, and renewed once more if a request is answered with 401.
2. **Kick off.** `GET [base]/$export?_outputFormat=application/fhir+ndjson[&_type=...]` with `Prefer: respond-async` and `Accept: application/fhir+json`; expects `202` and a `Content-Location`.
3. **Poll.** Follows `Retry-After` (seconds or HTTP date) and exponential back-off without it, logs `X-Progress`, retries `429`, `503` and `5xx` with a transient `OperationOutcome` (up to five times in a row), and fails on anything else with the server's diagnostics.
4. **Download.** Streams every file of the manifest to disk (gzip is decoded). The bearer token is sent only if the manifest says `requiresAccessToken=true`, and only to the origin of the FHIR base URL. The `error` files are downloaded too.
5. **Verify.** Reads every file back with the HAPI R4 parser in strict mode and checks resource type and count against the manifest.
6. **Release.** Sends `DELETE` on the status URL when done, when the wait limit is hit, and on Ctrl-C (a shutdown hook; tested on the failure path, not with an interactive Ctrl-C).

## Run it

```bash
./mvnw -q compile
./mvnw -q dependency:build-classpath -Dmdep.outputFile=target/cp.txt
```

```bash
# 1. a signing key (ES384 by default; --alg RS384 for RSA) and the public JWKS to register or publish
java -cp "target/classes:$(cat target/cp.txt)" de.ibourk.fhir.bulk.Cli keygen --out keys

# 2. an export
java -cp "target/classes:$(cat target/cp.txt)" de.ibourk.fhir.bulk.Cli export \
  --fhir-url https://fhir.example.org/fhir --client-id my-client --key keys/private.jwk.json \
  --type Patient,Observation --out export
```

(On Windows use `;` instead of `:` in the class path.) `export` options: `--token-url` (default: discovered), `--scope` (default `system/*.rs`), `--max-wait-minutes` (30), `--max-bytes` (2 GiB over all files). Without `--client-id` the export is unauthenticated, for servers that allow it. Files land in `export/001.Patient.ndjson`, ... and `export/errors/`. Exit codes: `0` ok, `1` failure, `2` usage, `3` finished, but the server reported errors or a file failed verification.

`keygen` writes `private.jwk.json` (keep it secret; it is git-ignored here) and `jwks.json`, which holds only the public key with the same `kid`. SMART wants the server to learn the public key at registration, preferably from a JWKS URL you host; this client does not host one.

### Against the SMART Bulk Data test server

[bulk-data.smarthealthit.org](https://bulk-data.smarthealthit.org) is a public reference server for exactly this. Its own page registers a client by posting a public JWKS to `/auth/register`, which returns the `client_id`, and builds the FHIR base URL from the options you pick. The same thing from a shell:

```bash
CLIENT_ID=$(curl -s -X POST https://bulk-data.smarthealthit.org/auth/register --data-urlencode "jwks@keys/jwks.json")
# {"err":"","page":10000,"tlt":15,"m":1,"del":0,"secure":1,"opp":0}, base64url-encoded: 100 patients, 10,000 resources per file, authentication required
FHIR=https://bulk-data.smarthealthit.org/eyJlcnIiOiIiLCJwYWdlIjoxMDAwMCwidGx0IjoxNSwibSI6MSwiZGVsIjowLCJzZWN1cmUiOjEsIm9wcCI6MH0/fhir
java -cp "target/classes:$(cat target/cp.txt)" de.ibourk.fhir.bulk.Cli export --fhir-url $FHIR --client-id "$CLIENT_ID" --key keys/private.jwk.json --out export
```

What I ran against it (ES384 and RS384 keys, throwaway test keys, 7 December 2026):

| Run | Result |
|---|---|
| `_type=Patient,Observation,Condition`, ES384, token endpoint discovered | 4 files: 100 Patient, 639 Condition, 10,000 + 6,315 Observation; all parsed with HAPI R4; `requiresAccessToken=true`; about 10 s |
| No `_type` (everything), RS384 | 20 files, 48 MB; all parsed; about 30 s |
| Authentication switched off on the server, no client id | `requiresAccessToken=false`, files fetched without a token |
| Simulated `transient_error` | one transient `500` on the status URL, retried, export completed |
| Simulated `file_generation_failed` | exit 1, "HTTP 500 - File generation failed" |
| Simulated `some_file_generation_failed` | exit 3, error file downloaded: "Failed to export 2.Patient.ndjson" |
| Simulated `file_expired` | exit 1, "HTTP 410 ... the file expired" (see the limits) |
| Simulated `request_invalid_token` and `request_expired_token` | token renewed once, server answered 401 again, exit 1 (the simulation rejects every token) |
| Simulated `token_invalid_scope`, `invalid_jti`, `token_expired_registration_token` | exit 1 with the OAuth `error` and description |

The server's documentation says it holds 100 synthetic Synthea patients and expires exports after 60 minutes.

## Tests

```bash
./mvnw verify
```

32 tests against a local mock authorization server and bulk server on the JDK `HttpServer` (generated RSA and EC test keys only). The mock token endpoint validates the assertion as the SMART profile requires: signature via the client's JWKS URL, `kid`, `typ`, algorithm, `iss` = `sub` = `client_id`, `aud`, `exp` within five minutes, and a `jti` it has not seen. The tests cover the assertion for RS384 and ES384, a wrong key, token caching and renewal, kick-off headers and query, polling with `Retry-After` and `X-Progress`, transient and fatal errors, token expiry in the middle of an export, tokens withheld from `requiresAccessToken=false` files and from other origins, gzip, the size limit, error files, count and type mismatches, the wait limit with `DELETE`, `404` after `DELETE`, and the command line with exit codes. CI runs `./mvnw verify`; it does not call the public server.

## Limits

- **System-level export only.** No `Group/[id]/$export` or `Patient/$export`.
- **Only `_type` and `_outputFormat`.** No `_since` (so no incremental export and no `deleted` files), `_elements`, `_typeFilter`, `patient`, `includeAssociatedData`, `organizeOutputBy` or `allowPartialManifests`; `Prefer: separate-export-status` is not sent. Every run is a full export, and nothing is resumed after a crash or a partly downloaded file.
- **Expired file links are not refreshed.** The IG lets a client fetch the manifest again for new links; this client fails with the server's error instead.
- **The token is never sent to another origin,** even when the manifest says `requiresAccessToken=true` and the file is hosted elsewhere. Such an export fails by design. Redirects are not followed.
- **Authorization:** `client_credentials` with a private key JWT only (RS384, ES384; no HS*, no client secret, no `jku` header). The client does not host its JWKS. The scope is whatever you pass; the client does not compare it with `scopes_supported`.
- **Time-outs and sizes:** connect 10 s, token and discovery request 30 s, status, kick-off and file requests 60 s until the response headers arrive. There is no read time-out on the file stream, so a stalled download waits until the connection fails. The export itself may take `--max-wait-minutes` (30) before it is cancelled. Files are streamed to disk, never held in memory; the default cap is 2 GiB over all files, set with `--max-bytes`. An aborted file leaves no partial file behind.
- **Verification is a parse, not a validation.** Every line is read with the strict HAPI R4 parser, so unknown elements count as problems, and the type and count are compared with the manifest. Profiles and terminology are not checked. Counts announced for error files are ignored: the test server announces a count that is not the number of messages in the file.
- **Polling and downloading are sequential.** One file at a time.
- **Tested against one public server** (above) and the mock; not against a production EHR. The test server runs the Bulk Data IG STU2 with some later features; the IG page I read is v3.0.0 (STU3).

## Related projects

[smart-ckd-monitor](https://github.com/yasssssssserrr/smart-ckd-monitor) is the user-facing side of SMART (EHR launch, CDS Hooks). [hl7v2-fhir-omop-pipeline](https://github.com/yasssssssserrr/hl7v2-fhir-omop-pipeline) loads FHIR resources into OMOP. See [how the projects relate](https://github.com/yasssssssserrr/yasssssssserrr#how-the-projects-relate).

## License

[MIT](LICENSE) © Yasser Ibourk
