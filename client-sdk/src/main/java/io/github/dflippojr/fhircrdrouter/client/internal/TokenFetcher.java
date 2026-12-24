package io.github.dflippojr.fhircrdrouter.client.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.dflippojr.fhircrdrouter.client.PayerCallException;
import io.github.dflippojr.fhircrdrouter.client.PayerCallPhase;
import io.github.dflippojr.fhircrdrouter.client.PayerExchangeListener;
import io.github.dflippojr.fhircrdrouter.client.auth.JwtSigner;
import io.github.dflippojr.fhircrdrouter.client.auth.OAuth2TokenClient;
import io.github.dflippojr.fhircrdrouter.client.auth.PemKeys;
import io.github.dflippojr.fhircrdrouter.core.AuthType;
import io.github.dflippojr.fhircrdrouter.core.ConnectionRecord;
import io.github.dflippojr.fhircrdrouter.core.RouterException;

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
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * The token cache, the shared fetch and the token request behind {@link OAuth2TokenClient}, which documents
 * them. It is here so that {@code CdsHooksClient} can pass the payer attempt number, which listeners are told,
 * without a public method that takes it (#232).
 */
public final class TokenFetcher {

    /** Refresh this long before the advertised expiry to avoid racing it. */
    public static final Duration EXPIRY_SKEW = Duration.ofSeconds(30);

    /** Longest a token is cached, whatever {@code expires_in} advertises. */
    public static final Duration MAX_CACHE_LIFETIME = Duration.ofHours(24);

    private static final String CLIENT_ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";

    /**
     * The fetch each waiting thread waits for. Shared by all clients, since a listener on one may call another.
     * With {@link Flight#owner} it shows a wait that could never end; see {@link #neverEnds}.
     */
    private static final Map<Thread, Flight> WAITING_FOR = new ConcurrentHashMap<>();

    private final PayerExchangeListener exchangeListener;
    private final Duration requestTimeout;
    private final Clock clock;
    private final JwtSigner jwtSigner;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<CacheKey, CachedToken> cache = new ConcurrentHashMap<>();
    private final Map<CacheKey, Flight> inFlight = new ConcurrentHashMap<>();

    /** {@code jwtSigner} signs the client assertion of {@code OAUTH2_PRIVATE_KEY_JWT} connections. */
    public TokenFetcher(Clock clock, JwtSigner jwtSigner, Duration requestTimeout,
                        PayerExchangeListener exchangeListener) {
        this.exchangeListener = Objects.requireNonNull(exchangeListener);
        this.requestTimeout = Objects.requireNonNull(requestTimeout);
        if (requestTimeout.isNegative() || requestTimeout.isZero()) {
            throw new IllegalArgumentException("requestTimeout must be positive");
        }
        this.clock = clock;
        this.jwtSigner = jwtSigner;
    }

    /**
     * As {@link OAuth2TokenClient#fetchAccessToken(HttpClient, ConnectionRecord, Supplier)}.
     *
     * @param attempt the payer attempt this token is for, as a listener is told
     */
    public String fetchAccessToken(HttpClient client, ConnectionRecord record, Supplier<String> secret, int attempt) {
        Objects.requireNonNull(secret, "secret");
        // The client secret or assertion must never go to the token endpoint in cleartext, directly or through
        // a redirect, and the assertion's jku must be https too (#156). jwksUrl is not in the cache key.
        EndpointUrls.requireNoRedirects(client);
        URI endpoint = EndpointUrls.requireTokenUrls(record);
        CacheKey key = cacheKey(record);
        CachedToken cached = cache.get(key);
        if (cached != null && clock.instant().isBefore(cached.refreshAt())) {
            return cached.accessToken();
        }
        Flight mine = new Flight(Thread.currentThread(), new CompletableFuture<>());
        Flight existing = inFlight.putIfAbsent(key, mine);
        if (existing != null) {
            return await(existing, record).accessToken();
        }
        CachedToken result = null;
        Throwable failure = null;
        try {
            // A previous flight may have finished between the cache read above and claiming the slot.
            cached = cache.get(key);
            if (cached != null && clock.instant().isBefore(cached.refreshAt())) {
                result = cached;
            } else {
                CachedToken fetched = requestToken(client, record, endpoint, secret.get(), attempt);
                // invalidate() during the flight detaches it: its result must not repopulate the cache.
                if (inFlight.get(key) == mine) {
                    if (fetched.refreshAt() != null) {
                        cache.put(key, fetched);
                    } else {
                        cache.remove(key);
                    }
                }
                result = fetched;
            }
            return result.accessToken();
        } catch (RuntimeException e) {
            // Other calls may be waiting on this flight: redact the failure under this call's EHR context
            // before any of them can see it (#164).
            RuntimeException safe = EhrRedaction.current().exception(e);
            failure = safe;
            throw safe;
        } catch (Throwable t) {
            // An Error, or a checked exception that secret threw without declaring it, as Kotlin, Groovy and
            // Lombok's @SneakyThrows can (#284).
            EhrRedaction ehr = EhrRedaction.current();
            failure = t instanceof Error || ehr.token() == null ? ehr.redacted(t)
                    : new RouterException(failed(record) + ": " + t.getClass().getName());
            throw t;
        } finally {
            // Every way out ends the wait of the calls that joined, also a failure in the handlers above (#284).
            // The slot is freed first, so a call made after a failure never joins the fetch that failed.
            inFlight.remove(key, mine);
            if (result == null && failure == null) {
                failure = new RouterException(failed(record));
            }
            mine.outcome().complete(new Outcome(result, failure));
        }
    }

    private static String failed(ConnectionRecord record) {
        return "Token fetch for payerId=" + record.payerId() + " failed";
    }

    /**
     * As {@link OAuth2TokenClient#exchangeFreshToken(HttpClient, ConnectionRecord, Supplier)}.
     *
     * @param attempt the payer attempt this token is for, as a listener is told
     */
    public String exchangeFreshToken(HttpClient client, ConnectionRecord record, Supplier<String> secret, int attempt) {
        Objects.requireNonNull(secret, "secret");
        EndpointUrls.requireNoRedirects(client);
        URI endpoint = EndpointUrls.requireTokenUrls(record);
        return requestToken(client, record, endpoint, secret.get(), attempt).accessToken();
    }

    private static CachedToken await(Flight flight, ConnectionRecord record) {
        Thread current = Thread.currentThread();
        // Publish this wait before looking for a cycle: of the threads that close one, the last to publish sees it.
        WAITING_FOR.put(current, flight);
        try {
            if (neverEnds(flight, current)) {
                throw new RouterException("Token fetch for payerId=" + record.payerId() + " would never end: a"
                        + " listener or credential provider called the client during a token fetch");
            }
            Outcome outcome = flight.outcome().join();
            if (outcome.failure() != null) {
                throw undeclared(outcome.failure());
            }
            return outcome.token();
        } finally {
            WAITING_FOR.remove(current);
        }
    }

    /** Throws {@code failure} as it is, a checked exception too: the cast is erased, so nothing checks it. */
    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException undeclared(Throwable failure) throws E {
        throw (E) failure;
    }

    /**
     * Whether {@code flight} cannot finish until {@code current} returns: {@code current} owns it, or its owner
     * is itself waiting, directly or through other owners, for a fetch that {@code current} owns. A thread
     * waits for a fetch while owning another only when a listener or credential provider makes a nested call.
     */
    private static boolean neverEnds(Flight flight, Thread current) {
        Flight next = flight;
        while (next != null && !next.outcome().isDone()) {
            if (next.owner() == current) {
                return true;
            }
            Flight link = WAITING_FOR.get(next.owner());
            // If the owner finished this fetch before the read above, the link may belong to a later call of its
            // own, which does not hold this fetch up. If it is still running, the link was made inside it.
            next = next.outcome().isDone() ? null : link;
        }
        return false;
    }

    /** Drops any cached token for this connection, e.g. after the payer returns 401. */
    public void invalidate(ConnectionRecord record) {
        CacheKey key = cacheKey(record);
        cache.remove(key);
        // Do not cancel a running fetch, but stop new callers joining it: it may hold the revoked token.
        inFlight.remove(key);
    }

    private CachedToken requestToken(HttpClient client, ConnectionRecord record, URI endpoint, String secret,
                                     int attempt) {
        List<String> scopes = record.scopes();
        StringBuilder form = new StringBuilder("grant_type=client_credentials");
        if (!scopes.isEmpty()) {
            form.append("&scope=").append(formEncode(String.join(" ", scopes)));
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(endpoint)
                .timeout(requestTimeout)
                .header("Content-Type", "application/x-www-form-urlencoded");

        // The credential this request puts on the wire, which the token server may echo in its error.
        String sentCredential;
        if (record.authType() == AuthType.OAUTH2_PRIVATE_KEY_JWT) {
            String assertion = jwtSigner.clientAssertion(record, PemKeys.readPrivateKey(secret));
            form.append("&client_assertion_type=").append(formEncode(CLIENT_ASSERTION_TYPE))
                    .append("&client_assertion=").append(formEncode(assertion));
            sentCredential = assertion;
        } else {
            sentCredential = secret;
            String credentials = formEncode(record.clientId()) + ":" + formEncode(secret);
            builder.header("Authorization", "Basic "
                    + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8)));
        }

        try {
            HttpRequest request = builder.POST(HttpRequest.BodyPublishers.ofString(form.toString())).build();

            Instant requestedAt = clock.instant();
            HttpResponse<String> response = ExchangeSender.send(client, request, null, record, PayerCallPhase.TOKEN, attempt, exchangeListener);
            if (response.statusCode() / 100 != 2) {
                throw new PayerCallException("Token request failed for payerId=" + record.payerId()
                        + " status=" + response.statusCode() + " body=", PayerCallPhase.TOKEN,
                        record.payerId(), request.uri(), response, tokenErrorBody(response.body(), sentCredential));
            }

            JsonNode json;
            try {
                json = mapper.readTree(response.body());
            } catch (IOException e) {
                // Jackson parse errors can include source content: never attach a token body or its parser cause.
                throw new RouterException("Token response for payerId=" + record.payerId() + " returned an unparseable body");
            }
            JsonNode accessToken = json == null ? null : json.get("access_token");
            // JSON null, objects, arrays and numbers would stringify to "null", "" or digits and be sent as a bearer token.
            // Text outside b64token (controls, CR/LF, non-Latin-1) is not a legal header value: the JDK would throw.
            if (accessToken == null || !accessToken.isTextual() || !BearerTokens.isB64Token(accessToken.textValue())) {
                throw new RouterException("Token response for payerId=" + record.payerId()
                        + " had no usable access_token");
            }

            // Measure expiry from when the request was sent, not when it returned.
            long expiresIn = expiresInSeconds(json.get("expires_in"));
            Instant refreshAt = null;
            if (expiresIn > 0) {
                // Clamp first: a huge value would overflow Instant and throw DateTimeException.
                long seconds = Math.min(expiresIn, MAX_CACHE_LIFETIME.toSeconds());
                refreshAt = requestedAt.plusSeconds(seconds).minus(EXPIRY_SKEW);
            }
            return new CachedToken(accessToken.textValue(), refreshAt);
        } catch (IOException e) {
            throw PayerCallException.transport("Token request I/O failure for payerId=" + record.payerId(),
                    PayerCallPhase.TOKEN, record.payerId(), endpoint, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw PayerCallException.transport("Token request interrupted for payerId=" + record.payerId(),
                    PayerCallPhase.TOKEN, record.payerId(), endpoint, e);
        }
    }

    /**
     * {@code expires_in} in seconds, or 0 when it is absent or unusable. RFC 6749 §5.1 makes it a
     * number, but some servers (older Azure AD endpoints) send a string such as {@code "3600"} (#105).
     * Both forms follow one rule: only a whole number written without a fraction or exponent is usable (#256).
     */
    private static long expiresInSeconds(JsonNode expiresIn) {
        if (expiresIn == null) {
            return 0;
        }
        if (expiresIn.isIntegralNumber() && expiresIn.canConvertToLong()) {
            return expiresIn.asLong();
        }
        if (expiresIn.isTextual()) {
            try {
                return Long.parseLong(expiresIn.textValue().trim());
            } catch (NumberFormatException e) {
                // "abc", "", "1.5", "1e3" or out of range: not cached, as for any other unusable value.
            }
        }
        return 0;
    }

    /**
     * Keeps only the RFC 6749 §5.2 (https://www.rfc-editor.org/rfc/rfc6749#section-5.2) {@code error} and
     * {@code error_description}, with {@code sentCredential} redacted: §5.2 lets {@code error_description}
     * be any human-readable text, so a server can echo what it rejected. That is the client secret for
     * {@code client_secret_basic}, or for {@code OAUTH2_PRIVATE_KEY_JWT} the signed {@code client_assertion},
     * which RFC 7523 §2.2 (https://www.rfc-editor.org/rfc/rfc7523#section-2.2) makes the client's credential:
     * a bearer at any server that does not enforce {@code jti} uniqueness until it expires (#195).
     */
    private String tokenErrorBody(String body, String sentCredential) {
        var safe = mapper.createObjectNode();
        try {
            JsonNode json = mapper.readTree(body);
            for (String field : List.of("error", "error_description")) {
                if (json != null && json.path(field).isTextual()) {
                    // During a hook call, the EHR's fhirAuthorization token is removed too (#164), before
                    // PayerCallException truncates the body.
                    safe.put(field, SecretScrubber.redact(json.get(field).asText(), sentCredential,
                            EhrRedaction.current().token()));
                }
            }
        } catch (IOException e) {
            // Non-JSON errors have no RFC 6749 fields; omit the raw body.
        }
        return safe.toString();
    }

    // tokenEndpoint and clientId presence are already enforced by ConnectionRecord for this authType.
    private static CacheKey cacheKey(ConnectionRecord record) {
        return new CacheKey(record.tokenEndpoint(), record.clientId(), record.scopes(), record.mtlsCredentialRef(),
                record.credentialRef(), record.authType());
    }

    private static String formEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /**
     * {@code mtlsCredentialRef} is null for records without mTLS, and {@code credentialRef} for records without
     * one. OAuth2TokenCacheKeyTest fails when a new {@code ConnectionRecord} component is not classified.
     */
    private record CacheKey(String tokenEndpoint, String clientId, List<String> scopes, String mtlsCredentialRef,
                            String credentialRef, AuthType authType) { }

    private record CachedToken(String accessToken, Instant refreshAt) { }

    /** A running fetch and the thread that runs it, which stays its owner after {@link #invalidate} detaches it. */
    private record Flight(Thread owner, CompletableFuture<Outcome> outcome) { }

    /**
     * How a fetch ended: one of the two is null. A failure is a value here, not the future's own exception, which
     * {@code join} would wrap in a {@code CompletionException} that copies its text.
     */
    private record Outcome(CachedToken token, Throwable failure) { }
}
