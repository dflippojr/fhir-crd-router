# Scaffolding Decisions (2026-09-13, confirmed 2026-09-15)

The architecture itself was locked in the 2026-09-12 scoping session (see the
`fhir-crd-payer-router` memory capsule). This file records the choices made
to actually generate a buildable repo, since those were left open. The user
confirmed all of them on 2026-09-15, with one change: the group ID and
package became `io.github.dflippojr` to match the GitHub account, which
Maven Central requires for `io.github.*` namespaces.

| Open question | Default chosen | Rationale / how to change it |
| --- | --- | --- |
| Repo/project name | `fhir-crd-router` | Matches the capsule's own working name. Rename the folder + `<name>` in root `pom.xml` if you want something else. |
| Java package/group ID | `io.github.dflippojr` | Matches the `dflippojr` GitHub account, which Maven Central requires for an `io.github.*` namespace. |
| Minimum Java version | 17 (LTS) | Modern enough for records/sealed types, old enough to be uncontroversial as a library baseline. This machine currently only has JDK 8 installed — you'll need a JDK 17+ (e.g. via Temurin) to actually build this. |
| Build tool | Maven | Slightly more conventional than Gradle for publishing a small library to Maven Central as a solo maintainer; also not currently installed on this machine (only `git` and JDK 8 were found) — install Maven 3.9+ before building. |
| Connection record persistence (v1) | Flat YAML file, behind a `ConnectionStore` interface | Mirrors the same pluggable-adapter pattern already locked for credentials. `FileBasedConnectionStore` is the default impl; swapping in a DB-backed store later is just a new implementation of the interface. |

## Follow-up session (2026-09-15)

- Build verified: `./mvnw verify` passes (17 tests) on JDK 21, and the
  quickstart runs end-to-end.
- Switched `maven.compiler.source/target` to `maven.compiler.release=17` so
  building on a newer JDK can't silently use post-17 APIs.
- Added the Maven wrapper (Maven 3.9.9) and a GitHub Actions CI workflow
  (JDK 17 + 21 matrix). The workflow is untested until the repo is pushed.
- `client-sdk`: in-memory OAuth2 token caching (honors `expires_in` with a
  30s skew) and a single retry with a fresh token on 401. Covered by new tests.
- Mock server and tests now use `order-sign`, a hook CRD actually defines,
  instead of `patient-view`.
- Fixed the quickstart run command (`-am exec:java` failed in the upstream
  modules).

## Schema change: explicit `clientId` (2026-09-15)

`ConnectionRecord` gained a `clientId` field, required when
`authType = OAUTH2_CLIENT_CREDENTIALS`. `credentialRef` now resolves to the
client secret alone. This matches RFC 6749, where the client ID is a public
identifier and only the secret is a credential. The token request uses
`client_secret_basic`, which servers are required to support.

Not built yet: CDS Hooks' own spec has CDS clients authenticate by sending a
JWT signed with the client's private key (the service verifies it against the
client's JWKS), and SMART Backend Services uses `private_key_jwt`. If real
payers expect either, that would be a new `authType` rather than a change to
this one.

## Typed CRD models + reference server testing (2026-09-15)

- Added typed contexts for all six CRD hooks (`CrdHookContext`), CRD prefetch
  keys (`CrdPrefetch`), `fhirServer`/`fhirAuthorization` on requests, and on
  responses: typed card `source`/`topic`, `systemActions`, discovery
  `prefetch` templates, and `CoverageInformation` parsing.
- FHIR resources are kept as Jackson `JsonNode`s instead of adding HAPI FHIR,
  to keep the library light. HAPI could be an optional adapter module later.
- Tested against the HL7 Da Vinci CRD reference implementation
  (`HL7-DaVinci/CRD`, built from `master` on 2026-09-15). Differences found
  between it and the 2.2.1 spec, which the client now handles:
  - It uses its own prefetch keys, not CRD's `patient`/`coverage`.
  - It returns coverage information inside card suggestions, not
    `systemActions`.
  - It uses the older `identifier` sub-extension instead of
    `coverage-assertion-id`, and adds `questionnaire`.
- The live test only checks that the right rule matched and that the response
  parses. The rule's decision depends on the server's CQL (for the synthetic
  patient it returned "No Prior Authorization required").

## Auth and mutual TLS (2026-09-15)

The user chose each of these when asked:

- **Mutual TLS is a transport setting, not an `authType`.** `MUTUAL_TLS` was
  removed from the enum and replaced by an optional `mtlsCredentialRef`, so it
  can be combined with any app-layer auth. CDS Hooks describes mTLS as used
  "alongside" JWTs, and a payer may require mTLS plus OAuth. This changes the
  schema locked in the 2026-09-12 scoping session. Nothing was published yet,
  so there was no compatibility cost.
- **New auth types.** `CDS_HOOKS_JWT` is the CDS Hooks 2.0 client JWT.
  `OAUTH2_PRIVATE_KEY_JWT` is the RFC 7523 client assertion used by SMART
  Backend Services.
- **New record fields.** `keyId` (`kid`), `jwksUrl` (`jku`), and `tenant`
  (the optional CDS Hooks claim, sent only when set).
- **JWT signing uses Nimbus JOSE+JWT** (10.9.1, no required transitive
  dependencies) rather than hand-written JWS code.
- **Algorithms are RS384 (RSA 2048+) and ES384 (EC P-384) only**, taken from
  the key, which are the algorithms CDS Hooks and SMART recommend.
- **Private keys are PKCS#8 PEM behind `credentialRef`.** The mTLS credential
  is a PEM bundle (certificate chain plus key). No secrets are stored on the
  record.
- **JWKS publishing is a helper (`Jwks`), not a hosted endpoint**, to stay
  library-first.
- **TLS 1.2 is the minimum** on clients the SDK builds, following the HRex
  guidance CRD points to.
- **Tests generate throwaway keys and certificates at runtime** (JDK
  `KeyPairGenerator` and `keytool`), so no private keys are committed.

## CRD reference server pin (2026-10-16)

The HL7 Da Vinci CRD reference implementation is the one check here that this
repo's author did not write, so it now runs on every PR and every push to
`master` (the `crd-ri` job in `ci.yml`, required through `gate`), not weekly.

- **Pinned.** CI builds the RI from the commit in `.github/crd-ri.ref`, now
  `43547c4e69052df4d3532972e4bd03f8d5317d13` (RI `master` on 2026-07-21). A
  red `crd-ri` run therefore means our change broke interop, not that the RI
  changed. The image is cached in `actions/cache` keyed by that commit, so only
  the first run after a bump builds it.
- **Drift.** `crd-reference-server.yml` runs the same tests against RI
  `master` every Monday. On failure it opens, or comments on, one issue
  titled "CRD RI master drift" listing the failing tests. On success with a
  newer commit than the pin it opens a PR that bumps the pin.
- **Bumping the pin.** Merge the drift job's PR, or by hand: put the new commit
  in `.github/crd-ri.ref`, replace the old commit wherever it is quoted
  (`git grep <old sha>`), and open a PR; its `crd-ri` job is the proof. A
  PR opened by the workflow token does not start CI, so close and reopen it.
  If the drift issue is open instead, either fix the client (the RI is right)
  or record the RI difference in this file and adapt the test.
- **RI quirk.** The pinned RI answers an `order-sign` context missing its
  required fields with HTTP 500 (it crashes), but a context with the wrong
  JSON type with 400. The error-semantics test uses the second, which CDS
  Hooks 2.0 allows ("MAY return other HTTP statuses, specifically 4xx and
  5xx").
- **No new auth.** The tests call the RI with `AuthType.NONE`, plus
  `fhirServer`/`fhirAuthorization` in the request body, which the client
  already supports. CDS Hooks client JWTs stay a separate decision.

## Inferno CRD client suite as a second judge (2026-10-17)

- The Inferno Da Vinci CRD test kit (v0.14.2, pinned in
  `tools/inferno/start.sh`) runs headlessly. `InfernoCrdClientSuiteTest`
  drives its CRD 2.2.1 client suite through Inferno's JSON API, using the
  kit's own conformant request bodies as fixtures. Evidence and per-test
  results are in [docs/inferno.md](./docs/inferno.md).
- The test asserts each Inferno verdict against a recorded expectation
  (`expected-results.json`), not "all pass". Some tests can never pass for a
  library run locally: card display to a user, the EHR's FHIR server, TLS on
  a local kit. A recorded expectation still catches a regression in any test
  that does pass.
- Attestations are answered truthfully. Registration is attested "true",
  because the `ConnectionRecord`s are the registration. Card display is
  attested "false", because a library has no UI to show cards in.
- It is manual dispatch only, not a gate. The kit build plus a cold HL7
  validator takes many minutes, and the validator needs `tx.fhir.org`.
- First finding: the SDK cannot send the request `extension` object, so it
  cannot send `davinci-crd.requestedVersion` or `davinci-crd.configuration`
  (#128).

## Only ACTIVE connections are routable (2026-10-22, #104)

`PayerRouter.resolve` returns a record only when its status is `ACTIVE`.
`INACTIVE` and `DEPRECATED` both throw the same "No active connection"
`RouterException` as a missing record, so no hook call goes to a payer
marked inactive. Before this only `DEPRECATED` was refused. The owner chose
this (option A on #104). `CdsHooksClient.verify` takes the record directly
and runs on any status, so a connection can be checked before it is
switched back to `ACTIVE`.

## Payer URLs must be https, except loopback (2026-10-29, #156)

`baseUrl`, `tokenEndpoint` and `jwksUrl` must be absolute `https` URLs with a
host. `http` is allowed only to a loopback host (`localhost`, `127.0.0.0/8`,
`[::1]`), decided from the literal host without DNS. The owner chose this on
#156: Q1 (A), Q2 (a), Q3 (i).

- **Why every environment.** [CDS Hooks 2.0, Security and
  Safety](https://cds-hooks.hl7.org/2.0/#security-and-safety) makes TLS a
  MUST with no sandbox carve-out, and sandbox and staging records often carry
  real-looking secrets. Before this, a `PRODUCTION` record with an `http`
  `baseUrl` sent its API key or bearer token in cleartext, and a set
  `mtlsCredentialRef` changed nothing: the JDK presents no client certificate
  over `http`. Loopback stays allowed for the quickstart, the CRD reference
  server and Inferno jobs, and the tests.
- **Enforced in the client, not the record.** `CdsHooksClient`,
  `OAuth2TokenClient` and `JwtSigner` check the URLs and throw
  `EndpointUrlException` before any credential read or request.
  `ConnectionRecord` still accepts any string, because
  `FileBasedConnectionStore` parses the whole file: a constructor check would
  let one old `http` record break `resolve` for every payer.
- **`jwksUrl` too.** The SDK never fetches it, but it goes into the `jku`
  header, and a payer fetching our keys over `http` lets a network attacker
  swap them. One rule for every URL on the record is easier to state.
- **Malformed URLs fail the same way.** A URL that is not absolute, has no
  host or has a scheme other than `http`/`https` throws the same exception
  naming the field and `payerId`, instead of a bare `IllegalArgumentException`
  from `URI.create`. `verify` reports it with no phase. Neither repeats the
  URL, which may hold userinfo or a secret in its query.
- **Redirect-following clients are refused, not followed by hand.** Only the
  record's URLs are checked, so a supplied `HttpClient` that follows
  redirects would let an `https` payer or token endpoint answer 307 to an
  `http` URL and have the JDK resend the POST, credentials included, in
  cleartext. `CdsHooksClient` and `OAuth2TokenClient` refuse a client whose
  `followRedirects()` is not `NEVER` with `IllegalArgumentException`, in the
  constructor and on every `fetchAccessToken`, before any credential is read
  or cached token returned. Following redirects in the SDK and checking each
  `Location` was the alternative, but CDS Hooks and RFC 6749 token calls have
  no need for redirects, and refusing is one check with nothing to get wrong
  about which headers to carry. The JDK default and every SDK-built client
  already use `NEVER`.
- **`fetchAccessToken` checks `jwksUrl` first.** Called directly, it checks
  `tokenEndpoint` and, for `OAUTH2_PRIVATE_KEY_JWT`, `jwksUrl` before the
  cache lookup, since `jwksUrl` is not in the cache key, and before the
  secret supplier runs, so a failing credential provider cannot hide the
  refusal. `EndpointUrls.requireTokenUrls` is the shared check, also used by
  the preflight of every `CdsHooksClient` call (in `PayerCallLoop.send`).

## Writes sweep killed writers' temporary files (2026-11-03, #120)

Both file stores write a `<target>.<random>.tmp` file and then move it into
place. A writer killed in between leaves the temporary file behind, one per
interrupted write. `CrashDurabilityIT` (#99) found them. Now the next write
deletes them first with `AtomicFiles.sweepOrphanedTemps`. It deletes only
regular files named `<target>.` + one or more characters + `.tmp`, does not
follow links or recurse, and ignores any failure, so a sweep never fails the
write that runs it. Reads never sweep: they take no lock that would make
them the only writer.

- **Credential store: under the store lock.** Every
  `secrets.properties.*.tmp` and `key.bin.*.tmp` is created while holding
  the per-directory mutex and the OS lock on `secrets.lock`. So a `put` or
  `remove` that holds both knows any such file is an orphan, whichever
  process left it, and sweeps before it changes anything.
- **Connection store: under the instance's write lock, by assumption.**
  `FileBasedConnectionStore` has no cross-process lock. Its class Javadoc
  already says one process, and ideally one instance, owns the file. The
  sweep runs inside `save`/`delete`'s write lock and relies on that
  assumption. If the assumption is broken, another instance's in-flight
  temporary file can be deleted under it, and that instance's write fails
  with an `UncheckedIOException` and leaves the file as it was. That is no
  worse than the lost updates the assumption already allows. A cross-process
  lock is out of scope.
- **No age threshold.** Sweeping only files older than some age would
  protect a writer in another process that breaks the assumption. But it
  would leave a fresh orphan in place, so "a completed write leaves no
  temporary files" could not be asserted without a clock seam. The liaison
  accepted this on #120.
- **Name collisions.** The pattern is a prefix match, so a connection file
  named `a.yaml.x` in the same directory as `a.yaml` has temporary files
  (`a.yaml.x.<n>.tmp`) that `a.yaml`'s sweep also matches. Keep connection
  files in a directory where no file name extends another's.

## Listeners never see the EHR's FHIR token (2026-11-12, #164)

A HOOK request may carry `fhirAuthorization`, an OAuth2 token for the EHR's
FHIR server ([CDS Hooks 2.0](https://cds-hooks.hl7.org/2.0/#passing-the-access-token-to-the-cds-service)).
`PayerExchange.requestBody` used to hold it verbatim, so a listener that
logged the exchange logged a live bearer token. `ExchangeSender` now replaces
`/fhirAuthorization/access_token` with `[REDACTED]` before delivery, and
replaces the token wherever else it appears in that HOOK exchange: every
string value and key of a JSON body, compared after decoding, and every
response header name and value.

- **Redact the field, not the bodies.** The alternative was a `toString()`
  that omits or summarises the bodies. Listeners exist to debug payer calls,
  and the body is the part they need. A `toString()` change would also leave
  `requestBody()` itself carrying the token, so a listener that serialised
  the record or logged the body field would still leak it. Redacting the
  one field closes both and keeps the rest of the body as sent.
- **Response echoes too.** A payer can echo the token back, for example in
  an error message or a header. The token is known at the time of delivery,
  so it is removed from the HOOK response body and headers as well.
- **Decode, don't enumerate.** JSON offers many spellings of one string, so
  a JSON body is parsed and each decoded string value and key is checked,
  rather than matching a list of escaped spellings in the text. A body that
  is not JSON has no decoding to apply: the raw and JSON-escaped spellings
  are replaced, and if a loose JSON decoding of the rest still shows the
  token, the body is omitted.
- **Exact re-serialisation.** A request body is re-serialised only when it
  has a `fhirAuthorization.access_token`, and a response body only when a
  string in it changed. Re-serialised text that would still contain the
  token, as is or decoded, is not delivered (`null`). It is read with exact decimals so numbers keep their
  original text. A HOOK body that cannot be read as JSON (not JSON, or past
  Jackson's read limits) is delivered as `null`. During a hook call the token
  is known from the request, so the response is still redacted. Only with the
  token unknown as well are the response body and headers dropped too: none
  can be checked, so all fail closed.
- **Not covered.** A token pasted by the caller into another field under a
  transformed spelling (base64 of it, say) is not found.
- **Partly readable JSON is not JSON.** The reader rejects trailing content
  and repeated keys, so a body Jackson would read only in part takes the
  non-JSON path. Whatever path a response body takes, if a loose JSON
  decoding of the result still shows the token, it is dropped.
- **Errors are always fresh.** Under an EHR token, an exception never
  leaves a hook call as itself or with its cause attached, whatever its
  text says: a parser exception can reference the request it was writing
  (and so the token) through its path, with clean text. At the call
  boundary, `EhrRedaction.exception` builds a fresh exception from the
  redacted message, the class names of the causes (never their messages:
  a credential provider's can describe secret material), the class and the
  redacted stack frames, with no cause or suppressed exceptions. The
  listener's transport `error` is a fresh copy too. The copy keeps the
  public type: `PayerCallException` and `EndpointUrlException` are rebuilt
  field by field, and other public JDK or SDK exceptions through their
  public `(String)` constructor. A caller's own exception class becomes a
  `RouterException` naming it, so the SDK never runs a caller's
  constructor. `PayerCallException`
  gained a cause-free `transport(..., boolean timedOut)` factory so
  `timedOut()` survives without the cause. A request with no
  `fhirAuthorization` has nothing to protect, so its exceptions are
  unchanged. An `AuditPersistenceException` passes through as is: callers
  must receive it by type, core builds it from an audit event with no
  cause, and its package-private constructor rules out a copy.
- **One context per call, every boundary.** Fixing exposure paths one at
  a time kept missing the next one, so the token is now handled as a class.
  `callHook` and `callHookRaw` open an `EhrRedaction` context from the
  request when they start. It is thread-local, because all of a call's
  sends and listener callbacks run on the calling thread, and that reaches
  the token client without changing its API. Each boundary reads it:
  `ExchangeSender` for every listener exchange of every phase (HOOK, TOKEN,
  a refresh after a 401), the token client's error body before truncation,
  and `EhrRedaction.exception` for every exception leaving either method.
  A token fetch shared by concurrent calls is redacted under the context
  of the call that sent it before any waiting call can see its failure.
  As a last check, an exchange that still shows the token is not
  delivered, and an exception copy that still shows it is replaced by a
  `RouterException` naming only the original class.
- **Payer call errors.** A HOOK `PayerCallException` gets the same treatment
  for its body (and so its message) and its kept headers, through
  `SecretScrubber.safeHookFailure`.

## Token scrubbing in one class (2026-11-19, #233)

The functions that remove a secret from what the SDK hands back used to live
in `ExchangeSender`, next to its HTTP transport and listener reporting, with
the echoed-credential helpers in `EchoedCredentials`. `EhrRedaction` called
six of them, and `ExchangeSender` read `EhrRedaction`'s context, so the two
depended on each other. Stage 1 of the #233 plan moves them, unchanged, into
`client.internal.SecretScrubber`.

- **Pure functions, one direction.** Every `SecretScrubber` function takes the
  secret to remove as a parameter. None reads the per-call `EhrRedaction`
  context, sends a request or keeps state. Code that reads the context reads
  it at the boundary and passes the token in: `ExchangeSender` for listener
  exchanges, `EhrRedaction.exception` for exceptions, `PayerCallLoop` for a
  failed HOOK response, and `OAuth2TokenClient` for its error body. So
  `EhrRedaction`, `ExchangeSender`, `PayerCallLoop`, `CdsHooksClient` and
  `OAuth2TokenClient` call `SecretScrubber`, and it calls none of them. A
  reviewer checking the #164 guarantee reads `SecretScrubber`, `EhrRedaction`
  and those call sites.
- **`safeHookFailure` takes the token.** It was the one helper that read the
  context itself. The payer call loop (`PayerCallLoop` since stage 3) now
  passes `EhrRedaction.current().token()`, on the same thread at the same
  point in the call. A package-private overload without the token serves the
  existing unit test, as `redactFhirAuthorization` already did for
  `redactRequest`.
- **Duplicates folded only where identical.** The two loops that removed the
  token from every header name and value are now `redactHeaders`. The
  listener's header loop stays separate, because it applies another policy:
  it keeps only the scheme of a request `Authorization` header and drops
  `Set-Cookie`. The two status-and-headers `HttpResponse` stubs are one stub.
  It reads the status, request, TLS session, URI and version from the payer's
  response only when one of them is asked for, as the old stub did.
  `PayerCallException` reads only the status and headers.
- **Stage 2: the transport is its own class.** `client.internal.BoundedHttp`
  sends one request and reads its body under two bounds: the request
  timeout covers the body as well as the headers, and a body over the limit
  fails instead of being buffered. Its code moved unchanged from
  `ExchangeSender`. It depends only on the JDK: it reads no `EhrRedaction`
  context and sees no listener. `ExchangeSender.send` wraps it with the
  listener reporting.
- **Stage 3: `CdsHooksClient` is a facade.** It keeps its constructors and
  methods, discovery, and the hook calls with their response parsing. The
  rest moved unchanged into package-private classes in `client`:
  `PayerCallLoop` (the auth header, the 401 re-authentication, the throttle
  retries and the redaction of a failed HOOK response), `MtlsClients` (the
  fingerprinted mutual TLS client cache), `CredentialLookup` (credential
  reads and the exceptions for a missing or unreadable credential) and
  `ConnectionVerifier` (how `verify` reports a catalog or a failure). The
  plan named the first three. The verify mapping moved too, because without
  it `CdsHooksClient.java` stayed at 397 lines, over the issue's limit of
  350. None of the four depends on `CdsHooksClient`.

## Not yet done

- No publishing config (Maven Central / GitHub
  Packages).
- No real payer has been contacted. The client has been tested against the
  HL7 Da Vinci CRD reference implementation running locally in Docker, but
  not against any payer's sandbox.
- Typed contexts don't validate against full FHIR profiles, and FHIR
  resources are untyped `JsonNode`s.

## Differential testing against the official validator (2026-10-17, #96)

`CoverageInformationValidator` is hand-written, so CI also asks HL7's own
validator. The `fhir-validator` job in `ci.yml` (part of `gate`) runs
`fhir-validator/run.sh`. The script downloads a pinned `validator_cli.jar`
(7.0.2, checked against its SHA-256) and validates two sets of resources
against `hl7.fhir.us.davinci-crd#2.2.1`:

- the corpus in `client-sdk/src/test/resources/coverage-information/cases`;
- every FHIR resource inside the test fixtures (`crd-ri/*.json`, and the
  quickstart's `mock-payer/*.json`).

The job rewrites the recorded verdicts and fails if they changed.
`CoverageInformationDifferentialTest` then requires our verdict to match the
official one on every corpus case.

- **HAPI stays out of the build.** The validator runs as a CI tool, not a
  Maven dependency, so the library keeps its `JsonNode` design (see "Typed
  CRD models").
- **No terminology server** (`-tx n/a`). The verdicts are reproducible and
  need no network beyond the package download. The coverage-information
  bindings are all to CRD's own code systems, which the validator checks
  locally.

Where we disagree on purpose (listed in `known-differences.json`):

- **Legacy `identifier` is a warning.** The reference implementation sends it
  in place of `coverage-assertion-id`, so we warn rather than fail; the
  official validator fails it.
- **The reference implementation's `coverageInfo` is a warning** (owner
  decision on #125, 2026-10-17). An undefined relative sub-extension url is
  an error, as the official validator's `Extension_EXT_SubExtension_Invalid`:
  open slicing admits only absolute urls. The reference implementation sends
  `coverageInfo`, a relative url CRD 2.2.1 does not define, so we warn about
  it like `identifier`, and reference server responses are not flagged as
  errors. `unknown-ri-coverage-info` stays in `known-differences.json`
  because we still call it valid; its `warning` path makes the differential
  test require the warning.
- **`crd-ci-q4` follows its text, not its FHIRPath.** The expression is
  `A and B implies C`. When `pa-needed` is not `satisfied`, `A` is empty, so
  `{} implies false` is empty and the invariant fails. Read literally, it
  forbids `doc-purpose = withpa` on every extension, including
  `pa-needed = auth-needed`, where withpa is the point. We check what the text
  says: withpa is wrong only after `satisfied` or `no-auth`.
- **The coverage reference must name a Coverage.** The official validator does
  not check the type of an unresolved literal reference, so it accepts
  `Patient/pat-1`. We reject it, because the profile's target is Coverage.

Disagreements that are our bugs: none open. #126 (we did not check inside
`detail`) is fixed, and `detail-missing-code` now agrees.

The reference implementation's response fixture fails the official
validator, as recorded above: legacy names, no `covered` or `date`, and a
DeviceRequest without `code` or `subject`. That is expected, and
`fixture-verdicts.json` records it.

## Gate guard (2026-10-18, #94)

CI's own checks can be weakened by the pull request they judge: delete a
test, add `@Disabled`, lower a JaCoCo `<minimum>`, or edit `ci.yml`. The
shared gate guard from `dflippojr/.github` flags those changes, and the
owner's `gate-change-approved` label is the only way past it.

- **Two copies, one trusted.** `ci.yml`'s `gate-guard` job runs on
  `pull_request`, so it comes from the pull request's head and a pull
  request can replace it with a green no-op. It stays inside `gate` as an
  early signal. The judge is `gate-guard-target.yml`: under
  `pull_request_target` GitHub runs it as it is on `master`, it fetches the
  pull request's commits as git objects and reads their diff, and it never
  checks out or runs pull request code. It posts the `gate-guard` check run,
  which the `master` ruleset requires next to `gate`.
- **Approval is bound to the newest push.** The trusted copy counts the
  label only when the owner's label event is later than GitHub's recorded
  push of the head commit, so a push after an approval needs a new one. The
  `ci.yml` copy only checks who applied the label.
- **Pinned by full SHA.** Both `uses:` lines and both `guard-ref`s name the
  same commit of `dflippojr/.github` main, so the script that judges a pull
  request is the one that was reviewed. Move all four together.
- **Known limit.** The required check is bound to the GitHub Actions app,
  not to this workflow. A pull request that adds a job with `checks: write`
  could overwrite or republish a `gate-guard` check run. Closing that needs a
  separate GitHub App identity for the guard (dflippojr/.github#24).

## Corpus edit check (2026-10-22, #131)

AGENTS.md says never to edit a corpus case to make it agree. The
`fhir-validator` and `crd-ri` jobs catch a changed verdict, but not a case
rewritten so that both sides agree. `.github/scripts/corpus-edit-check.sh`
turns the rule into a check. CI's `corpus-edit` job runs it on every pull
request, and it is one of `gate`'s needs.

- **What counts.** The corpus is
  `client-sdk/src/test/resources/coverage-information/cases/` and
  `client-sdk/src/test/resources/crd-ri/`. Modifying, renaming or deleting a
  file there fails the check unless the same diff, taken from the merge
  base, changes `known-differences.json` or `DECISIONS.md`. Adding a case
  always passes.
- **Escape hatch, not approval.** The owner chose a diff check in this repo
  over the shared gate guard's protected paths. Writing the reason down is
  the price of an edit, and a reviewer reads that reason. No label is
  needed.
- **Pull requests only.** A push to `master` has no base to compare with, so
  the job is skipped there and `gate` accepts that skip on a push.
- **The check runs from the base commit.** The job checks out the pull
  request's base commit apart from the pull request and runs the check and
  its test from there; the pull request's checkout is only the repository
  they inspect. So a pull request that edits a case and turns both scripts
  into no-ops still fails: its copies never run on it. A change to the
  scripts takes effect once it is merged, after review. The gate guard flags
  edits to `ci.yml`, which holds that wiring, but not `.github/scripts/`, so
  the check guards its own presence: a pull request that deletes or renames
  `corpus-edit-check.sh` or its test fails, and no escape hatch allows it.
  Without that, a merged deletion would leave the next pull request's base
  with no check. The one fallback is a base older than the check, the case
  for the pull request that adds it: the job then runs the pull request's
  copy and says so in a warning. To retire the check, remove the job from
  `ci.yml` first, which needs the owner's `gate-change-approved`.
- **Paths are read NUL by NUL.** The check reads `git diff -z` one
  NUL-terminated field at a time, and prints paths shell-quoted. A file name
  may contain a newline; split into lines, an added file named
  `a<LF>M<LF>DECISIONS.md` would pose as a changed `DECISIONS.md` and unlock
  the escape hatch.

## One definition for the auth-type predicates (2026-11-02, #185)

`AuthType` has two public predicates: `usesOAuth2Token()`, true for the two
OAuth2 client-credentials types, and `signsJwt()`, true for
`OAUTH2_PRIVATE_KEY_JWT` and `CDS_HOOKS_JWT`. `ConnectionRecord`,
`EndpointUrls` and the client (`PayerCallLoop` and `CredentialLookup` since
#233) ask them, not compare constants, so a new auth type is decided in one
place. The predicates are a small addition to the
`directory-core` API, chosen over a `core.internal` helper so the downstream
workbench can use them too.

Both are exhaustive switches with no `default`. Adding a constant is a compile
error until its author says which predicate it satisfies. The `||` chains they
replace would have let a new constant fall through silently. The `switch` in
`PayerCallLoop.applyAuth` (in `CdsHooksClient` until #233) and
`OAuth2TokenClient`'s single-constant check stay as they are.

Behaviour is unchanged. `ConnectionRecordTest` and `EndpointUrlsTest` pin, for
all five types, which fields each requires and which URLs each checks.

## Isolate an unreadable connection entry (2026-11-17, #231)

`FileBasedConnectionStore` used to bind the whole file as one
`ConnectionRecord[]`. One entry that failed to bind (a field its auth type
requires missing, or a property or enum constant this version does not know)
failed every read, so `resolve` failed for every payer, and failed `save` and
`delete`, which read first. The one consumer pins an older commit, so a writer
and a reader on different versions is a normal state. The owner chose option A
on the issue: isolate the entry, and make its own key throw a specific error
rather than read as absent. This is the rule #156 and #107 already state:
never fail the whole catalog for one entry.

- **Read.** The file is read as a list of raw nodes and each node is bound on
  its own. A node that does not bind becomes an `InvalidEntry` (index,
  payerId and environment where readable, and the problem class: the simple
  name of the root exception). The payerId and environment are read with the
  binding's own rules, so `environment: 2` is `PRODUCTION` there too. A key
  field written twice takes its last value there as well, as the record
  binding does (automated review at `dd5c066`: a one-property creator had
  failed on the repeat and lost the key, so the entry read as absent). A null
  payerId or environment argument matches nothing, as before. A file that is not YAML, or not a list, still
  fails as a whole.
- **Bind from the parser, write from a tree.** Each list item is bound
  straight from the YAML parser, item by item, the way the whole-file
  binding always bound it, so every scalar binds as before: `payerId: 1.10`
  is `"1.10"`, `environment: +2` is `PRODUCTION`, a decimal time keeps its
  nanoseconds. After an item fails, the parser skips to the item's end and
  the next item binds as usual. The tree is used only for the rewrite.
  Jackson's own tree turns `1.10` into `1.1`, so `StoredYaml` builds it
  instead: a plain number or boolean keeps its spelling and is written back
  unquoted. `ScalarShapeCorpusTest` checks about 60 scalar shapes, each in a
  string, a time and an enum field, against the old binding and through a
  rewrite. (Five automated review rounds on #238 found one shape at a time
  while items were bound from the tree.)
- **Known limit: a rewrite writes back only a plain tree.** (Since #239 this
  holds only for an entry that is written anew; see "A write changes only its
  own entry's text" below.) Jackson's YAML
  generator writes no tag, anchor or alias, and quotes a number with a
  leading zero; a tree keeps one value per mapping key. Each loss can change
  how an entry binds or break a newer reader, so the owner chose an
  allowlist over a growing blocklist (migration review round 3 on #238).
  - An untouched entry is written back only if its parsed tree is plain:
    mappings, sequences and scalars in any style (plain, quoted, block),
    with no anchor, alias, explicit tag or duplicate key. Every explicit tag
    counts, YAML's own (`!!str 3`) and a type id (`!<limit>`) alike. Anything
    else makes the value that holds it unwritable, and `save` and `delete`
    refuse, name each entry by position, key and field, and leave the file
    unchanged. What each construct would do in a rewrite:
    `environment: !!float 2` does not bind (a float is no enum index) but
    would come back as `2`, which binds as `PRODUCTION`. A complete record
    with `status: INACTIVE` and a second `status: ACTIVE` does not bind but
    would come back as a routable `ACTIVE`. A newer version's polymorphic
    field loses its type id (`futurePolicy: !<limit>`). A newer version's
    `@JsonIdentityInfo` object written twice (`- &1 count: 2`, `- *1`) loses
    its anchor, and the alias comes back as the string `"1"`, which the newer
    reader cannot resolve.
  - The check reads SnakeYAML's events, not Jackson's tokens. Jackson's
    parser does not report a scalar's anchor or a key's tag, so a check built
    on it would only block what Jackson happens to show. A tag or anchor on
    a key makes that key's value unwritable. A tag or anchor on the list
    itself, or a second YAML document (never read, so a rewrite would drop
    it), refuses writes for the whole file. A first document that is null
    (`null`, `~` or an empty `---`) holds no records, but a document after
    it refuses writes the same way (migration review 4: a save had replaced
    the file and erased it). A file with one such document, or none, stays
    writable. Events that do not match the tree the store read refuse the
    whole file too. Reads never depend on the check.
  - YAML reads a number with a leading zero as octal (`environment: 02` is
    2, `lastVerifiedAt: 010` is 8), and the generator writes it back
    quoted, as a string, which binds differently (`"02"` is no environment,
    `"010"` is epoch second 10). In a known field of a readable entry the
    rewrite writes the field's bound value instead (`PRODUCTION`, the
    instant), the value the store wrote before #231, so the entry binds as
    before. Anywhere else (an unreadable entry, or a field this version does
    not know) its type is unknown, and the write refuses. A known field is
    matched by its exact name: a name that holds `.` or `[` (`status.future`,
    `status[0]`) is a field of its own, never a path into `status`
    (migration review 5: a save had written `'010'` there). A refusal shows
    such a name quoted. Each plain number
    is checked by writing it through the generator and reading it back, so
    any other value the generator would change is caught the same way.
  - The entry's own repair still goes ahead: a save that sets the affected
    field writes over its stored value, and a delete removes the entry. An
    entry anchored or tagged as a whole cannot be written over, so any write
    that would rewrite it refuses. An anchor in one entry and its alias in
    another block deleting either, since the other entry would be rewritten;
    only a hand edit clears them.
  - History on #238: option 3 refused a tag that disagrees with its plain
    text; migration review round 2 added duplicate keys and type ids; round
    3 found anchors and aliases, and the owner replaced the blocklist with
    this allowlist. Accepting the loss (option 1) and taking round 3 as a
    follow-up were both rejected. A lossless emitter, or a rewrite that
    splices only the changed entry's bytes, is #239 (the splice was built).
- **Lookup.** `findAll` returns the readable records. `findByPayerIdAndEnvironment`
  for an invalid entry's key, and `findByPayerId` for its payer, throw
  `InvalidConnectionRecordException`, a `RouterException`. `findByPayerId`
  throws rather than return the payer's other records, because a silently
  partial answer is the "reads as absent" case the owner ruled out. The
  message names payer, environment, entry index and problem class only; the
  Jackson exception is not attached as the cause, because its message can
  quote a field value (as with #164's token).
- **Write.** `save` and `delete` rebuild the file from the raw nodes (until
  #239). An entry they do not touch is written back as read. `save` lays the record's fields
  over its key's node in place, so an unknown field survives, and appends a new
  key. `delete` removes an invalid entry by key, which is the repair path.
  Saving an existing key now keeps its position; it used to move it to the
  end. An entry with no stored `createdAt` or `updatedAt` keeps none, where a
  rewrite used to fill them in with the time of the read.
- **Unknown properties still make an entry invalid.** `ConnectionRecord` keeps
  Jackson's `FAIL_ON_UNKNOWN_PROPERTIES` (option C was declined). After an
  older writer's `save` over an entry a newer version wrote, the newer field
  survives and that key still does not resolve on the older version. An entry
  whose environment this version does not know matches no key, so the API
  cannot delete it; only a hand edit can.
- **Audit.** `AuditedConnectionStore` reads the old record before it writes.
  On `InvalidConnectionRecordException` it records a save as
  `connection.update` naming every audited field (the old values are
  unknown, and the save writes every field, a cleared one too), and a delete as
  `connection.delete`, so the wrapper is no barrier to repair.
- **Diagnostics.** `FileBasedConnectionStore.invalidEntries()` lists the
  invalid entries for an admin tool. It is not on `ConnectionStore`.

The issue planned three stages, the first refusing writes until lossless
writes landed. They shipped in one pull request, one commit each, so no
released version refuses writes.

## A nested token fetch fails instead of waiting for itself (2026-12-24, #267)

A listener or credential provider runs inside the token fetch it is called
for. If it calls the client for the same token, the call used to join its own
fetch and wait forever, and so did every later caller.

- **The nested call throws a `RouterException`.** Letting it send its own token
  request would report another TOKEN exchange to the same listener, without
  end.
- **Only a wait that can never end is refused.** `OAuth2TokenClient` records
  which thread owns each fetch and which fetch each thread waits for, and
  follows those links before it waits. That also catches two threads that
  fetch one record each and ask for the other's token. Refusing every nested
  wait would be simpler, but a provider that uses another record would then
  fail whenever a different thread happened to be fetching that record.
- **No time limit on other waits.** A slow credential provider can take longer
  than the request timeout. A callback that hands the call to another thread
  and waits for it still hangs; the documentation forbids it.

## Module names and internal packages before the first release (2026-12-24, #232)

The owner accepted these on 2026-11-17.

- **`Automatic-Module-Name` in each library jar, no `module-info.java`.** The
  names are `io.github.dflippojr.fhircrdrouter.core`, `.credential.local` and
  `.client`. Without them the module name would come from the jar's file name.
  Add `module-info.java` only when a consumer uses the module path.
- **`core.internal` and `client.internal` are not API.** Their
  `package-info.java` says so, and the Javadoc leaves them out. Nothing stops a
  class-path consumer from calling them.
- **The stores stay in `directory-core`.** Split them out when a consumer needs
  the client SDK without the stores.

## A write changes only its own entry's text (2026-12-24, #239)

`FileBasedConnectionStore` used to rebuild the whole file from a tree on every
`save` and `delete`. That lost every comment and quoting style, and an entry
with a tag, anchor or duplicate key blocked a write to any other entry. Now a
write replaces only that connection's part of the file. Every other byte is
copied.

- **The owner's allowlist rule (#231) was not dropped.** It stays for whatever
  is still written anew: the saved entry, and every entry of a list in flow
  style. An entry that is only copied needs no rule, because nothing of it goes
  through the YAML generator.
- **Where an entry is.** From the start of its dash's line to the end of the
  line that holds its last value. The places come from SnakeYAML's scanner
  tokens, not from the events: the end of a block's event lies past the comments
  after it, and the events do not show the dash. Marks count code points, so
  the text is cut as code points.
- **Comments and blank lines between entries belong to no entry and stay.** A
  comment above a deleted entry then stands above the next one. Guessing which
  comment describes which entry could delete a note someone needs, and a stale
  comment can be removed by hand. The saved entry's own comments, quoting and
  layout are lost, as before.
- **Refused, with the file unchanged:** removing or replacing an entry whose
  anchor an alias in another entry stands for (the last anchor of that name
  before the alias, since taking it away would silently hand the alias to an
  earlier one); a tag or anchor on the list itself; a second document; and what
  the allowlist refuses in an entry that is written anew.
- **The new text is parsed before it replaces the file.** Each copied entry
  must have the same YAML events and bind as before, and each written entry must
  read back as the tree that was meant. `createdAt` and `updatedAt` are compared
  through the events only, because a record with none takes the time of the
  read. Two cases are known to end here: a new entry after a block scalar with
  no line end at the end of the file (the line end would join the value), and a
  delete that brings a blank line, or a comment indented as deep, right behind a
  block scalar.
- **A list in flow style** (`[{...}]`) is written anew as a block list, so there
  an entry outside the plain tree still blocks every write. The same path
  handles `[]`, `null` and an empty document. Comments around the list stay.
- **A list left with no entry** is written as `[]`, in the place of the last
  entry, so the file still holds a list.
- **Not chosen:** a lossless YAML emitter, the other way out that #231 named. It
  would have to reproduce every layout, where a copy cannot get one wrong.

## A pretend payer for tests (2026-12-24, #282)

- **A module of its own that needs only the JDK.** `client-sdk` uses it in test
  scope, so it cannot use `client-sdk`. Its service list and default answers
  are therefore plain JSON text, and the tests of what the client does with a
  misbehaving payer are in `client-sdk`.
- **The quickstart has it as a normal dependency**, because the demo runs it
  from `main`. The quickstart is not a library; no library module has it
  outside test scope.
- **It always takes a free port on `127.0.0.1`,** so the quickstart no longer
  uses port 8089. `${pretendPayer}` in `sample-connections.yaml` stands for the
  address.
- **The default answer is one card and no FHIR resource.** Every FHIR resource
  in a fixture is checked by the official validator (#96). The quickstart's
  coverage-information answer therefore stays where `fhir-validator/run.sh`
  reads it, and the quickstart passes it in.
- **It checks no credentials.** A test asks for a refusal or an expiry instead.
- **`LoopbackPayer` stays for the client's own tests.** It takes any function as
  a responder and fails the test when one throws. Neither belongs in a small
  public tool.

## Every failed token fetch ends its waiting calls (2026-12-24, #284)

Calls for the same token share one fetch. A fetch that ended in a checked
exception left the calls waiting for it hanging. Java checks declared
exceptions only at compile time, so a credential provider in Kotlin, or one
with Lombok's `@SneakyThrows`, can throw one.

- **The fetch is completed in a `finally` block,** not in one handler for each
  kind of exception. That also covers a failure in the handlers themselves.
- **A waiting call gets the same exception as the call that ran the fetch,** as
  it already did for unchecked ones, although neither declares it. Wrapping it
  would copy the provider's text into a message of the SDK's own. In a call that
  carries an EHR token, waiting calls get a `RouterException` that names only
  the class, because they may belong to another EHR call (#164).
- **The slot is freed before the waiting calls are woken,** so a call that tries
  again at once starts a new fetch instead of joining the one that failed.

## Undeclared exceptions from a credential provider are read failures (2026-12-24)

`CredentialProvider.resolve` declares no checked exception, but a provider in
Kotlin or Groovy, or one with Lombok's `@SneakyThrows`, can throw one.

- **Anything a provider throws except an `Error` is a failed read,** with the same
  `RouterException` and `verify` report as a `RuntimeException`. An `IOException`
  used to be reported as a transport failure of the payer call. After an
  `InterruptedException` the thread stays interrupted.
- **A provider's `Error` is not a failed read.** It passes through, as before.
- **A hook call has one way out.** `EhrRedaction.call` runs `callHook` and
  `callHookRaw`, and everything they throw follows the rules of #164, instead of
  only `RuntimeException`.
- **An `Error` is copied by those rules too, and stays an `Error`.** Letting it
  pass would need a reason why its text is always safe, and a provider can write
  any text. Turning it into an exception would hide it from callers and frameworks
  that treat errors differently. `AssertionError` and a public `java.*` class with a
  public `(String)` constructor keep their class; any other, `java.io.IOError` for
  one, becomes a plain `Error` that names it. The waiting calls of a shared token
  fetch get the same copy.
