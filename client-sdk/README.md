# client-sdk

Given a resolved `ConnectionRecord` (from `PayerRouter.resolve(...)`), calls
the payer directly — the router itself never makes this call.

- `discoverServices(record)` — hits the payer's standard
  `GET {baseUrl}/cds-services` and returns the parsed service list. Nothing
  is cached or curated by the router; this always asks the payer live.
  Each `CdsServiceDescriptor` includes the payer's `prefetch()` templates.
- `callHook(record, serviceId, request)` — typed response (`cards()`,
  `systemActions()`, `coverageInformation()`) plus `rawJson()` passthrough on
  the same `CdsHookResponse`.
- `callHookRaw(record, serviceId, request)` — raw `JsonNode` only.

## Discovery diagnostics

`discoverServicesRaw(record)` fetches the original discovery `JsonNode`, preserving
scalar types and unknown properties before typed descriptor parsing can coerce them.
It shares discovery authentication, mutual TLS, timeouts, configured retries,
typed HTTP errors and the redacted exchange listener. Each call to either discovery
API makes one discovery operation plus configured retries; neither caches catalogs.

Validation is offline and opt-in:

```java
JsonNode catalog = client.discoverServicesRaw(record);
List<CdsDiscoveryValidator.Violation> findings = CdsDiscoveryValidator.validate(catalog);
for (CdsDiscoveryValidator.Violation finding : findings) {
    System.out.printf("%s %s: %s%n", finding.severity(), finding.path(), finding.message());
    // ERROR services[0].id: id is required and must be a nonblank string
}
```

`{"services":[]}` is a valid empty catalog with no findings. `{}` and
`{"services":{}}` are invalid catalogs with an error at `services`, even though
lenient `discoverServices(record)` returns an empty list for all three.
Typed discovery does not automatically validate.

The validator checks CDS Hooks 2.0 discovery shapes, nonblank textual `id`, `hook`
and `description`, optional textual `title`, and optional `prefetch` objects whose
values are nonblank strings. Findings have severity `ERROR` and immutable,
deterministic ordering: service order, then `id`, `hook`, `description`, `title`,
and prefetch keys in input order. Malformed parents produce no child findings.
Unknown properties, custom hooks, payer-specific prefetch keys and IDs repeated
across hooks are accepted. Nonblank checks follow the SDK's diagnostic convention;
this does not execute FHIR queries, expand templates or validate full FHIR profiles.

## Verifying a connection

`verify(record)` answers "does this connection work?" in one call that returns a
`ConnectionVerification` report instead of throwing:

```java
ConnectionVerification report = client.verify(record);
System.out.println(report.ok() + " " + report.hooks() + " " + report.failureReason());
if (report.ok()) {
    store.save(record.withLastVerifiedAt(report.checkedAt()));
}
```

It makes exactly the discovery exchange (plus the token exchange and configured
retries when they apply) through the same pipeline as `discoverServicesRaw`, so the
exchange listener sees it as usual. It never calls a hook. `ok` is true only when
discovery returns 2xx, parses as JSON and `CdsDiscoveryValidator` has no findings.

On an OAuth2 connection `verify` always exchanges a fresh token: exactly one token
request per call, whatever the cache holds, so a secret rotated to a bad value under
the same `credentialRef` fails `verify` with the token endpoint's status instead of
passing until the cached token expires. Payer calls keep using the cache. `verify`
neither reads nor changes the cache: a failure leaves a cached token in place and a
success does not refresh it. Its token serves only that call and its configured
retries, and a discovery 401 is reported without a second exchange.

| Outcome | `findings` | `failurePhase` | `failureStatus` |
| --- | --- | --- | --- |
| Valid catalog | empty | empty | empty |
| Invalid catalog, e.g. `{}` | validator findings | empty | empty |
| Payer HTTP error on discovery | empty | `DISCOVERY` | the status |
| Token endpoint error (OAuth2) | empty | `TOKEN` | the status |
| Refused connection or timeout | empty | the phase | empty |
| Missing credential | empty | `TOKEN` for OAuth2, else `DISCOVERY` | empty |
| Credential provider throws (key mismatch, unreadable secrets file) | empty | `TOKEN` for OAuth2, else `DISCOVERY` | empty |
| URL refused (`http` to a non-loopback host, or malformed; see "Endpoint URLs") | empty | empty | empty |

The report also carries `payerId`, `environment`, `checkedAt`, `elapsed`,
`serviceCount` and the sorted, deduplicated set of advertised `hooks`.
`failureReason` is short text such as `discovery request returned HTTP 401`, built
from the failure type, phase and status only. It never includes response bodies,
headers, credential contents or exception messages, and neither does `toString()`.
Other connection setup errors, such as an unreadable signing key, are reported as
`connection could not be verified: <exception type>` with no phase. A credential
provider failure is reported as `credential could not be read: <exception type>`.
A refused URL is reported as `<field> <problem>`, for example
`baseUrl must use https: http is allowed only to a loopback host`, and never
repeats the URL.
A `null` record still throws, and so does an `AuditPersistenceException` from an
`AuditedCredentialProvider`: the audit protocol says to stop and report, so `verify`
does not swallow it.

`callHook`, `discoverServices` and their raw forms wrap a credential provider's
exception in a `RouterException` whose cause is the original; its message does not
repeat the provider's. That includes a checked exception the provider does not
declare, which Kotlin, Groovy and Lombok's `@SneakyThrows` allow. An `AuditPersistenceException` propagates unchanged.

The SDK does not write to a store. Save `record.withLastVerifiedAt(report.checkedAt())`
yourself when the report is `ok`. Verification does not change `ConnectionStatus`,
run on a schedule or check every record in a store. It runs on a record of any
status, while `PayerRouter.resolve` returns only `ACTIVE` records.

## CRD requests and responses

Typed hook contexts follow the CRD 2.2.1 logical models, in
`io.github.dflippojr.fhircrdrouter.client.crd`:

| Record | Hook | Required |
| --- | --- | --- |
| `CrdHookContext.OrderSign` | `order-sign` | `userId`, `patientId`, `draftOrders` (Bundle) |
| `CrdHookContext.OrderSelect` | `order-select` | `userId`, `patientId`, `selections` (1+), `draftOrders` (Bundle) |
| `CrdHookContext.OrderDispatch` | `order-dispatch` | `patientId`, `dispatchedOrders` (1+) |
| `CrdHookContext.AppointmentBook` | `appointment-book` | `userId`, `patientId`, `appointments` (Bundle) |
| `CrdHookContext.EncounterStart` | `encounter-start` | `userId`, `patientId`, `encounterId` |
| `CrdHookContext.EncounterDischarge` | `encounter-discharge` | `userId`, `patientId`, `encounterId` |

FHIR resources stay as Jackson `JsonNode`s, so there's no HAPI FHIR
dependency. The records validate required fields, `[ResourceType]/[id]`
references, and that bundles are Bundles. They don't validate full FHIR
profiles.

```java
CdsHookRequest request = CdsHookRequest.of(
        new CrdHookContext.OrderSign("Practitioner/prac-1", "pat-1", null, draftOrdersBundle),
        CrdPrefetch.builder()
                .patient(patient)
                .coverage(coverageBundle)
                .put("somePayerSpecificKey", otherBundle) // whatever discovery asked for
                .build());

CdsHookResponse response = client.callHook(record, serviceId, request);
for (CoverageInformation info : response.coverageInformation()) {
    info.covered(); info.paNeeded(); info.docNeeded(); info.coverageAssertionId();
}
```

To give the payer access to your FHIR server as well, use
`request.withFhirServer(url, new CdsHookRequest.FhirAuthorization(token, "Bearer", expiresIn, scope, subject))`.
[CDS Hooks 2.0](https://cds-hooks.hl7.org/2.0/#passing-the-access-token-to-the-cds-service)
requires every one of those fields, so the record rejects a null or blank
`accessToken`, `scope` or `subject`, a null `expiresIn`, and any `tokenType`
other than `Bearer` (null means `Bearer`). When the token has `patient/`
scopes, use the six-argument constructor to send `patient`, the FHIR id the
token is restricted to. `expiresIn` is the token's lifetime in seconds, so
the record also rejects an `expiresIn` of 0 or less: if the token is about to
expire, refresh it rather than send a lifetime that has run out.
`toString()` prints `accessToken=[REDACTED]` in place of the token; the JSON
sent to the payer still carries it, and a `PayerExchangeListener` sees
`"access_token":"[REDACTED]"` in its place (see
[Exchange logging and tracing](#exchange-logging-and-tracing)). A `fhirAuthorization` without a `fhirServer` is
[not allowed](https://cds-hooks.hl7.org/2.0/#http-request_1), so
`withFhirServer(null, auth)` throws `IllegalArgumentException`.

**Prefetch keys vary by payer.** CRD recommends keys like `patient` and
`coverage`, but the HL7 reference implementation asks for its own keys
(`deviceRequestBundle`, `coverageBundle`, ...). Build prefetch from what the
payer's discovery response lists.

### Expanding prefetch templates

`PrefetchTemplates.expand(templates, request)` fills a service's prefetch
templates from the request's context, so you can run them against your own
FHIR server:

```java
CdsServiceDescriptor service = client.discoverServices(record).stream()
        .filter(s -> s.id().equals(serviceId)).findFirst().orElseThrow();
CdsHookRequest draft = CdsHookRequest.of(context, null);

PrefetchTemplates.Expansion expansion = PrefetchTemplates.expand(service.prefetch(), draft);
CrdPrefetch.Builder prefetch = CrdPrefetch.builder();
expansion.queries().forEach((key, query) ->
        prefetch.put(key, myFhirServer.search(query))); // e.g. Coverage?patient=pat-1&status=active
expansion.unresolved().forEach((key, reason) ->
        log.debug("not prefetching {}: {}", key, reason)); // e.g. context.encounterId is absent

CdsHookResponse response = client.callHook(record, serviceId, CdsHookRequest.of(context, prefetch.build()));
```

Only keys in `queries()` may go into the prefetch map. CDS Hooks says a client
"MUST NOT send any prefetch template key that it chooses not to satisfy", so
leave every `unresolved()` key out (the payer can still query `fhirServer` for
it, if you grant access).

A key you did run but that found nothing is different: CDS Hooks says the
template key "MUST have a value of null", so send it as no data rather than
omitting it. Use `prefetch.putNoData("coverage")` (or `put(key, null)`), and
`CdsHookRequest` serializes it as `"coverage":null`.

Supported tokens follow [CDS Hooks 2.0](https://cds-hooks.hl7.org/2.0/#prefetch-tokens):
- `{{context.<field>}}` for root-level string, number or boolean context
  fields. Works for every `CrdHookContext` record and for `Map` contexts.
- `{{userPractitionerId}}`, `{{userPractitionerRoleId}}`, `{{userPatientId}}`
  and `{{userRelatedPersonId}}`, taken from `context.userId` when it is a
  reference of that type (`Practitioner/prac-1` gives `userPractitionerId` =
  `prac-1`; the other three are then unresolved).

A key is unresolved, with a short reason, when a field is absent or not a
primitive (`draftOrders`), the token is a nested path such as the reference
implementation's `{{context.draftOrders.DeviceRequest.id}}`, the token is
unknown or a FHIRPath expression, a `{{` is never closed, or the value is
only dots (`.`, `..`): `Patient/..` would walk up the FHIR base path, so it
is not a usable id (`a..b` is, and still expands). A blank value is
unresolved too, as is a blank id after the `Practitioner/` (or other) prefix
of `context.userId`. Blank means empty or only whitespace, Unicode space
separators (`\p{Z}`, such as U+00A0) or invisible format characters
(`\p{Cf}`, such as U+200B). A context value that is a type prefix with a
blank or dots-only id after it (`Practitioner/`, `Patient/..`) is unresolved
as well, so `PractitionerRole?practitioner={{context.userId}}` never asks for
a reference with no id. FHIR servers
[ignore empty search parameters](https://hl7.org/fhir/R4/search.html#errors),
so `Coverage?patient=&status=active` would fetch every patient's Coverage,
and a key a blank value cannot satisfy must not be sent
([CDS Hooks](https://cds-hooks.hl7.org/2.0/#prefetch-tokens)). Reasons name
fields, never their values, so logging them does not leak patient
identifiers. Values matching the FHIR id pattern are inserted as is; anything
else is percent-encoded (UTF-8, space as `%20`) so it cannot add query
parameters or path segments. Percent-encoding alone does not stop a value
from adding FHIR search syntax: a server URL-decodes before it reads `,` as
OR and `|` or `$` as separators, so `%2C` is still an OR. So after the
template's `?`, a value's `\`, `,`, `$` and `|` are first backslash-escaped,
as [FHIR search escaping](https://hl7.org/fhir/R4/search.html#escaping)
requires: `patientId` = `pat-1,pat-2` gives
`Coverage?patient=pat-1%5C%2Cpat-2&status=active`, one search for the
literal id `pat-1,pat-2`, which matches nothing, rather than a search for
both patients. Before the `?` (`Patient/{{context.patientId}}`) a value is
only percent-encoded, since search syntax does not apply there. `expand` never throws for template content. Both maps are
immutable and keep the template key order. It does not run queries, fetch
resources, evaluate FHIRPath or cache discovery.

**Coverage information shows up in more than one place.** CRD 2.x returns it
as an `update` system action carrying the `ext-coverage-information`
extension. The reference implementation puts it inside card suggestion
actions instead, and uses older sub-extension names (`identifier` rather than
`coverage-assertion-id`). `coverageInformation()` searches both places and
accepts both names.

### Validating coverage information

Parsing is lenient on purpose. To tell a payer what is wrong with a
determination, check it against the CRD 2.2.1 `ext-coverage-information`
profile:

```java
for (CoverageInformation info : response.coverageInformation()) {
    for (CoverageInformationValidator.Violation v : CoverageInformationValidator.validate(info)) {
        System.out.printf("%s %s: %s%n", v.severity(), v.path(), v.message());
        // ERROR extension[date]: date is required
    }
}
```

`validate(JsonNode)` takes the raw extension object instead. Each `Violation`
has a `severity` (`ERROR` or `WARNING`), a `path` such as
`extension[coverage-assertion-id]`, and a plain-language `message`. The rules
are hand-written from the published StructureDefinition (no FHIR validator
dependency): required sub-extensions and their cardinality, value types, the
required code bindings for `covered`, `pa-needed`, `doc-needed`, `doc-purpose`
and `info-needed`, the FHIR `date` format, a `coverage` reference to a
Coverage, and invariants `crd-ci-q1` to `crd-ci-q9` (cited in the message).
Sub-extensions the profile does not define are allowed only with an absolute
url, since the profile's slicing is open to other extensions but a relative
url must name one of its own; an unknown relative url such as `note` is an
`ERROR`. The internals of `detail` are not checked.

The reference implementation's own names are a `WARNING`, not an `ERROR`:
the pre-2.x `identifier` in place of `coverage-assertion-id`, and
`coverageInfo`. The reference implementation's responses also
get `ERROR`s for missing `covered` and `date`, which 2.2.1 requires.

## Testing against the HL7 CRD reference implementation

`CrdReferenceServerTest` runs only when `CRD_RI_BASE_URL` is set:

```sh
docker build -t crd-ri "https://github.com/HL7-DaVinci/CRD.git#$(cat .github/crd-ri.ref)"
docker run -d -p 18090:8090 crd-ri
CRD_RI_BASE_URL=http://127.0.0.1:18090/r4 ./mvnw -pl client-sdk -am test
```

CI does the same thing on every PR and push (the `crd-ri` job, part of
`gate`), against the RI commit pinned in `.github/crd-ri.ref`. The weekly
`CRD reference server drift` workflow runs the tests against RI `master`. Use host port 18090, not 8090: 8090 is often taken by other
local services, and `localhost` can hit a different listener over IPv4 than
over IPv6.

## Testing against the Inferno CRD client suite

`InfernoCrdClientSuiteTest` runs only when `INFERNO_BASE_URL` is set. Start
the kit with `tools/inferno/start.sh` (from the repo root). See
[docs/inferno.md](../docs/inferno.md) for what each Inferno test checks and
how this library does.

## Authentication

App-layer auth comes from `record.authType()`. Mutual TLS is configured
separately (next section), so it can be combined with any of these.

### Endpoint URLs

`baseUrl`, `tokenEndpoint` (OAuth2) and `jwksUrl` (when a JWT is signed) must
each be an absolute `https` URL with a host. `baseUrl` must also have no
query or fragment, since the SDK appends `/cds-services` and the service id
to it ([CDS Hooks 2.0, Discovery](https://cds-hooks.hl7.org/2.0/#discovery)).
Plain `http` is allowed only to a loopback host: `localhost`, an IPv4 literal
in `127.0.0.0/8`, or `[::1]`. The
check reads the literal host and never resolves it, so `localhost.evil.example`
and `127.0.0.1.evil.example` are refused. The rule holds in every
`Environment`, because
[CDS Hooks 2.0, Security and Safety](https://cds-hooks.hl7.org/2.0/#security-and-safety)
says all data "MUST be transmitted over channels secured using ... TLS" and has
no carve-out for sandboxes.

A refused or malformed URL throws `EndpointUrlException`, a `RouterException`
whose `field()` names the field and whose message names the `payerId` but not
the URL. It is thrown before any credential is resolved, any token is
requested or any request is sent, from `discoverServices`, `callHook` and their
raw forms, `OAuth2TokenClient.fetchAccessToken` and `JwtSigner`. `verify`
reports it as a failure instead (see "Verifying a connection").
`ConnectionRecord` itself accepts any string, so a connections file with an
`http` record still loads and the other payers in it still resolve.

Only the record's URLs are checked, so an `HttpClient` you pass to
`CdsHooksClient` or `OAuth2TokenClient`, or to `fetchAccessToken`, must not
follow redirects. The JDK default, `HttpClient.Redirect.NEVER`, is fine. A
client with `NORMAL` or `ALWAYS` throws `IllegalArgumentException` before
anything is read or sent: the JDK would resend the request, credentials
included, to the `Location` without this check, for example from an `https`
payer to an `http` URL. With `NEVER`, a 3xx from a payer or token endpoint
fails the call as a `PayerCallException` with that status.

| authType | What is sent | Record fields | `credentialRef` resolves to |
| --- | --- | --- | --- |
| `NONE` | No `Authorization` header. | | |
| `API_KEY` | `Authorization: Bearer <secret>` | | the API key |
| `OAUTH2_CLIENT_CREDENTIALS` | Bearer token from the token endpoint, requested with `client_secret_basic` (RFC 6749) | `tokenEndpoint`, `clientId`, `scopes` | the client secret |
| `OAUTH2_PRIVATE_KEY_JWT` | Bearer token from the token endpoint, requested with a signed `client_assertion` (RFC 7523 / SMART Backend Services) | `tokenEndpoint`, `clientId`, `keyId`, `jwksUrl`?, `scopes` | PKCS#8 PEM private key |
| `CDS_HOOKS_JWT` | A CDS Hooks 2.0 client JWT, signed per request | `clientId` (the `iss`), `keyId`, `jwksUrl`?, `tenant`? | PKCS#8 PEM private key |

OAuth2 tokens are cached in memory per (token endpoint, client ID, scopes,
`mtlsCredentialRef`, `credentialRef`, `authType`), so connections that call the
token endpoint under different client certificates, or one with and one without
mTLS, never share a token (an RFC 8705 certificate-bound token only works with its
own certificate), and a connection is never served a token that another
connection's credential earned. `keyId` and `jwksUrl` are not in the key, so a wrong
`keyId` on a connection that shares a cached token is not noticed until that token
expires.
Entries last until 30 seconds before `expires_in`, with `expires_in` capped at 24 hours.
`expires_in` is accepted as a positive whole number or, for authorization servers
that send it as a string (older Azure AD endpoints), a numeric string such as
`"3600"`; responses without `expires_in`, or with any other value (`"abc"`,
`"1.5"`, `"0"`, `null`), aren't cached. A token response whose
`access_token` is missing, `null`, blank or not a string is rejected with a
`RouterException` in the TOKEN phase, and nothing is cached. If the payer returns 401 on an OAuth2 connection, the cached token is
dropped and the request is retried exactly once with a fresh token. Concurrent
fetches for the same cache key share one token request.

For both OAuth2 auth types, the client secret or private key is looked up from
the `CredentialProvider` only when a token request is actually sent: on a cold
cache, after expiry, after a 401, or on every `verify`. A call served from a cached token does not
resolve it, so an audited provider records no `credential.resolve.*` event for
it. As a result, a secret that is missing from the provider, or removed after a
token was issued, is reported when the next token request needs it, not on calls
that a still-valid cached token serves. Removing a local secret does not revoke
a token at the payer. Concurrent callers that share one token request share one
secret lookup, and a lookup failure fails every caller waiting on that request.
`API_KEY` and `CDS_HOOKS_JWT` resolve their secret on every request.

### Signed JWTs

`CDS_HOOKS_JWT` and `OAUTH2_PRIVATE_KEY_JWT` both sign short-lived JWTs:
- **Lifetime and headers:** each JWT expires 5 minutes after issue, gets a
  fresh `jti`, and carries `kid` = `keyId` plus `jku` = `jwksUrl` when set.
- **CDS Hooks JWT claims:** `iss` = `clientId`; `aud` = the exact service URL
  being called (for example `https://payer/cds-services/order-sign-crd`);
  `tenant` is included when set.
- **Client assertion claims:** `iss` = `sub` = `clientId`; `aud` = the token
  endpoint.
- **Algorithm:** set by the key. RSA keys of 2048+ bits sign with RS384, and
  EC P-384 keys with ES384, the algorithms both specs recommend. Other curves
  and smaller RSA keys are rejected.

The payer needs your public key. Build a JWK Set and host it at `jwksUrl`,
or send it to the payer directly:

```java
String json = Jwks.builder()
        .add("key-2026-09", PemKeys.readPublicKey(publicKeyOrCertificatePem))
        .toJson();
```

To rotate keys, publish the old and new keys together. Then move `keyId` and
`credentialRef` to the new key, and drop the old key from the JWK Set once
nothing uses it.

Generate a P-384 key in the expected format with:

```sh
openssl ecparam -name secp384r1 -genkey -noout | openssl pkcs8 -topk8 -nocrypt -out signing-key.pem
openssl ec -in signing-key.pem -pubout -out signing-key.pub.pem
```

## Mutual TLS

Set `mtlsCredentialRef` on a record to connect with a client certificate.
Mutual TLS needs an `https` `baseUrl` (and `tokenEndpoint`): over `http` the JDK
sends no client certificate, so the "Endpoint URLs" rule above refuses such a
record before the certificate is even read, except for a loopback host. The
secret it resolves to is a PEM bundle: the certificate chain (leaf first)
followed by the PKCS#8 private key. Each `CdsHooksClient` retains one current
`HttpClient` per credential reference and restricts it to TLS 1.2 and 1.3.
Calls to the OAuth2 token endpoint use that same client. Unchanged credential
content reuses the client; rotation atomically replaces it, dropping the cache's
strong reference to the obsolete client. Calls already using that client can
finish; it is not forcibly closed. On Java 17, resource and idle selector thread
reclamation is left to the JDK and is not immediate. An invalid replacement
fails the initiating call without discarding the previously valid cache entry.

To trust a sandbox's private CA, pass a trust store:
`CdsHooksClient.builder(credentials).httpClient(httpClient).mtlsTrustStore(trustStore).build()`.
Connections without mutual TLS use the `HttpClient` you pass in, so set its `SSLContext` yourself
if those also need a custom trust store.

Beyond that single 401 retry, the only retry is the opt-in `Retry-After` policy
described under "Throttling and Retry-After" below. There is no backoff and no
connection pooling tuning. This is still a v1 client meant to show the flow
works, not a hardened production SDK.

## Payer call errors and timeouts

Discovery, token and hook HTTP failures throw `PayerCallException`, a subclass
of `RouterException`, so existing catch blocks still work. `phase()` returns
`PayerCallPhase.DISCOVERY`, `TOKEN` or `HOOK`; `payerId()` and `uri()` identify
the call. `statusCode()` is an `OptionalInt`, empty for transport failures,
interruptions and timeouts. `timedOut()` distinguishes HTTP request/connect
timeouts from other transport errors; the cause preserves the transport error,
except in a hook call whose request carries a `fhirAuthorization`, where no cause
is attached (see [Exchange logging and tracing](#exchange-logging-and-tracing)).

`responseHeaders()` returns immutable, case-insensitive Java `HttpHeaders`
containing only `WWW-Authenticate`, `Retry-After`, `Content-Type`, `X-Request-Id`
and `X-Correlation-Id`. `responseBody()` and the body included in the message
are limited to 4096 UTF-8 bytes, without splitting a character. Token error
bodies include only textual RFC 6749 `error` and `error_description` fields
([§5.2](https://www.rfc-editor.org/rfc/rfc6749#section-5.2)); non-JSON token
errors become `{}`.

A payer that echoes the credential it rejected does not get it into the
exception. Before the body is kept, and so before it is cut at 4096 bytes, each
occurrence of the credential sent on the failing attempt becomes `[REDACTED]`:

| Phase | Credential redacted |
|---|---|
| `DISCOVERY`, `HOOK` | the `Authorization` bearer: the API key, the OAuth2 access token or the CDS Hooks JWT |
| `TOKEN`, `OAUTH2_CLIENT_CREDENTIALS` | the client secret, in `error` and `error_description` |
| `TOKEN`, `OAUTH2_PRIVATE_KEY_JWT` | the signed `client_assertion` ([RFC 7523 §2.2](https://www.rfc-editor.org/rfc/rfc7523#section-2.2)), in `error` and `error_description` |

Only the credential exactly as sent is matched. An echo the payer re-encodes,
such as the Base64 `Authorization: Basic` value or a JSON-escaped `\/`, is not
redacted.

On a `HOOK` failure the EHR's `fhirAuthorization` token is also removed, the same
way as for an exchange listener (see [Exchange logging and
tracing](#exchange-logging-and-tracing)): from every decoded string in a JSON
body, from the raw and JSON-escaped spellings in any other body (which is dropped
if a loose decoding still shows the token), and from the kept header names and
values. This happens before the body is cut at 4096 bytes. When the hook request
carries a `fhirAuthorization`, every exception the call throws is a fresh one with
no cause (see below): a transport failure's `PayerCallException` keeps
`timedOut()` without one, and the class name of each cause is listed in the
message as `(cause: <class>)` (cause messages are left out: a credential
provider's can describe secret material). Successful token bodies are never
attached to exceptions. Hook and discovery bodies may contain sensitive clinical
data; take care when logging them.

```java
try {
    client.discoverServices(record);
} catch (PayerCallException e) {
    e.phase();
    e.statusCode();
    e.responseHeaders().firstValue("Retry-After");
    e.timedOut();
}
```

Existing constructors use a **10-second timeout per request**, including token
requests and the OAuth2 401 retry. SDK-built clients (including mutual TLS)
use a **5-second connect timeout**. These are per-exchange budgets, so a token
fetch and a retried hook can take multiple request budgets in total. The
request timeout covers the whole response, body included, so a body still
arriving when it runs out fails with a timeout. A response body larger than
`CdsHooksClient.MAX_RESPONSE_BYTES` (16 MiB) fails as a transport error
without being buffered. That failure has no HTTP status, even on an error
response, so neither the OAuth2 401 refresh nor a policy retry on 429 or 503
applies to it.

```java
CdsHooksClient client = CdsHooksClient.builder(credentials)
        .requestTimeout(Duration.ofSeconds(3))
        .connectTimeout(Duration.ofSeconds(2))
        .build();

// With a custom HTTP client and optional mTLS trust store:
CdsHooksClient custom = CdsHooksClient.builder(credentials)
        .httpClient(httpClient)
        .mtlsTrustStore(trustStore)
        .requestTimeout(Duration.ofSeconds(3))
        .connectTimeout(Duration.ofSeconds(2))
        .build();
```

Both durations must be positive. A supplied `HttpClient` keeps its own connect
timeout; set it on that client's own builder. `connectTimeout` then applies only
to the mutual TLS clients the SDK builds. For a standalone token client, use
`OAuth2TokenClient.builder(httpClient)`, which has `requestTimeout` (10 seconds by
default) and `exchangeListener`. Nothing is retried by default.

The `CdsHooksClient` constructors and `CdsHooksClient.retryPolicy(...)` are
deprecated and go away before 1.0. A built client does not change when its
builder is changed or used again.

### Throttling and Retry-After

`PayerCallException.isRateLimited()` is true for HTTP 429, and `retryAfter()`
returns an `Optional<Duration>` parsed from `Retry-After` in either form (delta
seconds or an HTTP-date). A date in the past gives `Duration.ZERO`; a missing or
invalid value gives an empty `Optional`.

Retry is **off by default**. To opt in, give the client a `RetryPolicy`:

```java
CdsHooksClient client = CdsHooksClient.builder(credentials)
        .retryPolicy(new RetryPolicy(2, Duration.ofSeconds(3)))
        .build();
// at most 2 throttled attempts per call, plus one re-authentication; at most 3 seconds of total waiting
```

Only 429 and 503 responses with a usable `Retry-After` are retried, and only
`Retry-After` sets the wait; there is no exponential backoff. If the payer asks
for more than the remaining `maxTotalWait`, the call fails at once with the
`PayerCallException`, whose `retryAfter()` tells you what the payer wanted.
Each attempt is reported to the `PayerExchangeListener` with its own `attempt`
number. Network errors and timeouts are never retried, and the existing single
OAuth2 401 retry is separate. **CDS Hooks calls are interactive** (a clinician is
waiting), so keep the limits small and prefer failing fast.


## Exchange logging and tracing

Register a `PayerExchangeListener` with the builder. The default does nothing:

```java
CdsHooksClient client = CdsHooksClient.builder(credentials)
        .exchangeListener(exchange -> System.out.printf("%s %s %s status=%s %d ms%n",
                exchange.phase(), exchange.method(), exchange.uri(),
                exchange.statusCode().isPresent() ? exchange.statusCode().getAsInt() : "transport-error",
                exchange.elapsed().toMillis()))
        .build();
```

Each immutable `PayerExchange` identifies the `PayerCallPhase`, payer, environment,
HTTP method, URI and attempt, with an `Instant startedAt` and monotonic `Duration
elapsed` measuring the HTTP send (excluding authentication and listener execution).
Headers are immutable, case-insensitive `HttpHeaders`; bodies are strings.
`statusCode` is an `OptionalInt`; transport failures, interruptions and timeouts
have no status or response body, empty response headers and the original exception
in `error`. HTTP error responses have a status and body with no transport error.
Exchanges are delivered before parsing, including failed or malformed responses.

OAuth2's 401 retry reports TOKEN 1, HOOK 401 attempt 1, TOKEN 2, HOOK attempt 2
when a fresh token is required initially. Cached tokens produce no HTTP exchange.
`verify` always reports one TOKEN exchange on an OAuth2 connection, and does not
repeat it after a discovery 401.
Discovery retries use the same attempt numbering. Callbacks run synchronously in
send order; exceptions from the listener are ignored. Keep callbacks brief, and
make listeners thread safe if you share the SDK client across threads. No logging,
metrics or tracing framework dependency is required.

A listener must not call the client it is registered on. It runs inside the call
it is told about, so during a TOKEN exchange the token is still being fetched:
a nested call for that token fails with a `RouterException`, which only the
listener sees, and the outer call finishes normally. A nested call from a
`CredentialProvider` whose secret is being read fails the same way, and fails the
outer call too unless the provider catches it. A listener must not wait for
another thread that makes such a call either: the client cannot detect that, and
both threads would wait forever.

Before delivery, the SDK replaces Authorization values with their scheme plus
`[REDACTED]` and drops Set-Cookie headers. TOKEN request bodies are omitted (`null`),
and TOKEN response bodies become JSON containing only scalar `token_type`,
`expires_in` and `scope` fields; malformed or non-JSON responses become `{}`.
These rules also apply to unsuccessful token requests. In a HOOK request body,
`fhirAuthorization.access_token` (the EHR's FHIR token) becomes `"[REDACTED]"`.
The token is also replaced with `[REDACTED]` wherever else it appears in the HOOK
exchange, so a payer that echoes it back cannot leak it into your logs: in every
string value and object key of a JSON request or response body, compared after
JSON decoding so no escape spelling (`\/`, `\uXXXX` and so on) hides it, and in
every response header name and value. A JSON body is re-serialised only if
something in it changed; otherwise it is delivered byte for byte. A response body
that is not JSON (an HTML error page, say) has the raw and JSON-escaped spellings
replaced, and is delivered as `null` if a loose JSON decoding of what is left
still shows the token. A copy that has been transformed, such as base64-encoded or
split up, is not found. A JSON body whose re-serialised text would still contain
the token anywhere is delivered as `null`. The rest of the body, including the
other `fhirAuthorization` fields, is kept as sent. If the HOOK request body cannot
be read as JSON (it is not JSON, or it is past Jackson's read limits, such as a
string over 20 million characters), its request body is delivered as `null`.
Within `callHook` and `callHookRaw` the token is still known from the request, so
the response body and headers are redacted as usual. Only when the token is
unknown as well (an exchange outside such a call whose body cannot be read) are
the response body delivered as `null` and the response headers as empty. A
response body counts as JSON only if all of it is one JSON value with no repeated
key; anything else takes the non-JSON path. When the token is known, a transport
error always reaches the listener as a fresh exception of the same kind
(`IOException`, `HttpTimeoutException`, `HttpConnectTimeoutException` or
`InterruptedException`) whose message names the original class, with the token
removed and no cause. Nothing else is redacted.

During `callHook` and `callHookRaw`, one redaction context for the request's EHR
token covers the whole call. Every exchange the listener receives during the call
is redacted with it, whatever its phase: the HOOK attempts, and the TOKEN
exchanges, including a token refresh after a 401 (the TOKEN allowlist above still
applies first, and then the token is removed from its `scope`, headers and error).
Every exception that leaves either method is replaced by a fresh one, whether or
not its text shows the token, because an exception can also reach the token
through objects it references (a parser's path back to the request it was writing,
say). The fresh exception is built only from the original's message with the token
removed, the class names of its causes, its class, and its stack frames with the
token removed from any frame naming it. It has no cause and no suppressed
exceptions. Its class is the original's: `PayerCallException` keeps phase, payer,
status, `timedOut()`, the redacted body and kept headers, and the URI with the
token replaced by `REDACTED` (or no URI if that is not enough);
`EndpointUrlException` keeps `field()`, `payerId()` and `problem()`; any other
public JDK or SDK exception with a public `(String)` constructor
(`IllegalArgumentException`, `RouterException`, ...) is rebuilt as the same class.
Any other class, such as your own credential provider's exception type, becomes a
`RouterException` naming it. An `Error` is replaced by the same rules and stays an
`Error`: `AssertionError` and a public `java.*` class with a public `(String)`
constructor keep their class, any other becomes a plain `Error` naming it. A call
whose request has no `fhirAuthorization` throws its exceptions unchanged. So does an `AuditPersistenceException` from an
audited credential provider: callers must receive it by type, and it holds only a
fixed message, an operation state and ids. When concurrent calls share one token
fetch and it fails, the failure is redacted with the context of the call that sent
it before the other calls receive it. An exchange that would still show the token
after all of this is not delivered.

**PHI:** apart from that token, HOOK request and response bodies pass through exactly
as sent and received. They may contain protected health information (PHI). The
listener owns what it logs, traces, stores and retains;
apply your deployment's access and retention controls. Discovery bodies also pass
through. The quickstart prints metadata only, one line per HTTP exchange.

### Metadata-only listener for audit logging

`PayerExchangeListener.metadataOnly` hands your consumer an immutable
`PayerExchangeMetadata` with only: phase, payerId, environment, method, attempt,
startedAt, elapsed, optional statusCode and an `Outcome`. It never includes URIs,
bodies, headers, exceptions or messages, and holds no reference to the exchange.

```java
CdsHooksClient audited = CdsHooksClient.builder(credentials)
        .exchangeListener(PayerExchangeListener.metadataOnly(m -> System.out.printf(
                "%s payer=%s env=%s %s attempt=%d start=%s status=%s %d ms %s%n",
                m.phase(), m.payerId(), m.environment(), m.method(), m.attempt(), m.startedAt(),
                m.statusCode().isPresent() ? m.statusCode().getAsInt() : "none",
                m.elapsed().toMillis(), m.outcome())))
        .build();
```

`Outcome` is `HTTP_SUCCESS` (2xx), `HTTP_ERROR` (any other status), `TIMEOUT`
(including connect timeout), `INTERRUPTED`, or `TRANSPORT_ERROR`. It describes the HTTP
attempt only: a 200 with a malformed body is `HTTP_SUCCESS` even if the SDK then fails to
parse it. Limitations: `payerId` is passed through as the configured opaque identifier and
must be non-sensitive (as must any host-supplied identity); the projection cannot sanitize
a misconfigured one. It supplies no initiating actor or source, logical-call correlation,
durable retention, integrity guarantee or final parser outcome; the host must provide that
context when integrating the audit foundation. The rich listener above is unchanged.
