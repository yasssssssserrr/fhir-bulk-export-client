# Architecture

A backend service (an analytics platform, a data warehouse load, a research export) has no user to log in and needs a lot of data at once. Two standards cover it:

- **SMART Backend Services** (SMART App Launch 2.x) authenticates the service itself: it proves possession of a registered private key by signing a short-lived JWT, and receives a short-lived access token.
- **FHIR Bulk Data Access** (`$export`) runs the export asynchronously on the server and hands out the result as one NDJSON file per resource type (or several).

This client implements the client side of both.

## Flow

```mermaid
sequenceDiagram
    participant C as Client (Cli / Exporter)
    participant A as Authorization server
    participant F as FHIR server
    participant D as File server (same origin)

    C->>F: GET /.well-known/smart-configuration
    F-->>C: token_endpoint
    Note over C,A: registered out of band: client_id and the public JWKS
    C->>A: POST token endpoint: client_credentials, client_assertion (RS384/ES384 JWT)
    A-->>C: access_token, expires_in
    C->>F: GET /$export?_type=... (Prefer: respond-async)
    F-->>C: 202 Accepted, Content-Location: status URL
    loop until 200
        C->>F: GET status URL
        F-->>C: 202, X-Progress, Retry-After
    end
    F-->>C: 200, manifest: output[], error[], requiresAccessToken
    loop every file
        C->>D: GET file URL (Bearer token only if requiresAccessToken)
        D-->>C: NDJSON stream, written to disk
    end
    C->>F: DELETE status URL
    F-->>C: 202 Accepted
```

## Classes

| Class | Responsibility |
|---|---|
| `ClientKeys` | Generates RS384 (RSA 2048) and ES384 (EC P-384) keys, `kid` = JWK thumbprint; loads a private JWK; renders the public JWKS to register or publish |
| `BackendAuth` | Discovery of the token endpoint; builds and signs the client assertion; token request; token cache with a 30 s renewal margin |
| `BulkExportClient` | Kick-off, status polling, cancel, one file download. Owns the HTTP rules: the 401-once retry, transient retries, `Retry-After`, which requests carry the token |
| `Manifest` | The parsed output manifest (`output`, `error`, `deleted`, `requiresAccessToken`, `transactionTime`) |
| `Exporter` | One whole run: kick-off, wait, download output and error files, verify, release the job; `cancelActive()` for Ctrl-C |
| `NdjsonCheck` | Reads a file back line by line with the strict HAPI R4 parser; type and count against the manifest |
| `Cli` | `keygen` and `export`, exit codes |

`Cli` is the only class that reads arguments, prints and exits; the rest is a library that takes a `java.net.http.HttpClient`, a `Clock` and a log callback, which is how the tests drive it.

## Decisions

- **No framework.** The service is a command line tool with three HTTP calls; Spring would add startup time and configuration for nothing. The JDK `HttpClient` covers it, Nimbus JOSE+JWT signs the assertion (as in smart-ckd-monitor, which verifies JWTs with it), HAPI FHIR parses the output.
- **A new assertion for every token request.** The server rejects a `jti` it has seen within the assertion lifetime, so an assertion is never reused. The lifetime is one minute; the profile allows five.
- **The token goes where the manifest says, and only to the FHIR server's origin.** `requiresAccessToken=false` means a capability URL, and the IG says not to send a token there. For `true`, sending a bearer token to a host the server merely named in a JSON document would hand the token to whoever controls that document, so a file on another origin fails the export instead. This is stricter than the IG, which allows separate file servers; the cost is listed in the README.
- **Files are streamed and capped.** Each file is copied from the response stream to a `.part` file and moved into place when complete, so a failed or oversized download leaves nothing that looks finished. A total byte cap guards the disk.
- **Verification reports, it does not repair.** Problems in a file, or a non-empty `error` file, change the exit code to 3 but keep what was downloaded, so the caller decides.
- **The server job is always released.** `DELETE` on the status URL cancels a running export and, after completion, tells the server the files can go. It runs on success, on the wait limit and, through a shutdown hook, on Ctrl-C and on a failure after kick-off.
- **A mock that checks, not one that agrees.** The test authorization server validates the assertion against the SMART rules and rejects replays, so a test that gets a token has proved the assertion is right; a mutation that sends the token to a `requiresAccessToken=false` file makes a test fail.

## What is not covered

See the Limits section of the README: group and patient-level exports, `_since` and the other kick-off parameters, expired-link refresh and resumable downloads are not implemented.
