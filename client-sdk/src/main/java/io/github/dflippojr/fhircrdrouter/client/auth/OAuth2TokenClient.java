package io.github.dflippojr.fhircrdrouter.client.auth;

import io.github.dflippojr.fhircrdrouter.client.CdsHooksClient;
import io.github.dflippojr.fhircrdrouter.client.PayerExchangeListener;
import io.github.dflippojr.fhircrdrouter.client.internal.EndpointUrls;
import io.github.dflippojr.fhircrdrouter.client.internal.TokenFetcher;
import io.github.dflippojr.fhircrdrouter.core.ConnectionRecord;
import io.github.dflippojr.fhircrdrouter.core.RouterException;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * OAuth2 client-credentials token fetch for
 * {@code OAUTH2_CLIENT_CREDENTIALS} and {@code OAUTH2_PRIVATE_KEY_JWT} connections.
 *
 * <p>Follows RFC 6749: the client ID is a non-secret identifier stored on
 * the record ({@link ConnectionRecord#clientId()}), and only the client
 * secret lives behind {@code credentialRef}. The pair is sent with the
 * {@code client_secret_basic} method (HTTP Basic, each part form-urlencoded
 * first per §2.3.1), which authorization servers are required to support.
 *
 * <p>For {@code OAUTH2_PRIVATE_KEY_JWT}, {@code credentialRef} instead
 * resolves to a PEM private key, and the client authenticates with a signed
 * {@code client_assertion} (RFC 7523, as profiled by SMART Backend Services).
 *
 * <p>Tokens are cached in memory per (token endpoint, client ID, scopes,
 * mTLS credential ref, {@code credentialRef}, auth type), so records that reach the token
 * endpoint under different client certificates, or one with and one without mTLS, never
 * share a (possibly certificate-bound, RFC 8705) token, and a record is never served a
 * token that another record's credential earned (#192). The secret passed to
 * {@code fetchAccessToken} is not in the key, only the record's reference to it. Entries last
 * until {@code expires_in} minus {@link #EXPIRY_SKEW}, with {@code expires_in}
 * capped at {@link #MAX_CACHE_LIFETIME}. {@code expires_in} must be a positive whole number, sent as a JSON
 * number or, by some servers, as a string: {@code 3600} or {@code "3600"}. A token response with no
 * {@code expires_in}, or any other value in either form ({@code 1.5}, {@code "1.5"}, {@code 1e3}, {@code 0},
 * {@code "abc"}, {@code null}), is not cached. One whose {@code access_token} is not
 * a string in the RFC 6750 {@code b64token} form is rejected with a {@link RouterException}
 * and never cached. Callers that get a 401 from the
 * payer should {@link #invalidate} and fetch again, since a payer can revoke
 * a token before its advertised expiry.
 *
 * <p>{@code tokenEndpoint}, and {@code jwksUrl} for {@code OAUTH2_PRIVATE_KEY_JWT}, must be an absolute
 * {@code https} URL, or {@code http} to a loopback host; anything else throws
 * {@link io.github.dflippojr.fhircrdrouter.client.EndpointUrlException} before a cached token is returned,
 * the secret is resolved or a request is sent (CDS Hooks 2.0,
 * <a href="https://cds-hooks.hl7.org/2.0/#security-and-safety">Security and Safety</a>). Every
 * {@link HttpClient}, the client's own and one passed to {@code fetchAccessToken}, must not follow
 * redirects ({@link HttpClient.Redirect#NEVER}, the JDK default): one that does throws
 * {@link IllegalArgumentException}, since a redirect would carry the secret to an unchecked URL.
 */
public final class OAuth2TokenClient {

    /** Refresh this long before the advertised expiry to avoid racing it. */
    static final Duration EXPIRY_SKEW = TokenFetcher.EXPIRY_SKEW;

    /** Longest a token is cached, whatever {@code expires_in} advertises. */
    static final Duration MAX_CACHE_LIFETIME = TokenFetcher.MAX_CACHE_LIFETIME;

    private final HttpClient httpClient;
    private final TokenFetcher fetcher;

    public OAuth2TokenClient(HttpClient httpClient) {
        this(httpClient, CdsHooksClient.DEFAULT_REQUEST_TIMEOUT);
    }

    public OAuth2TokenClient(HttpClient httpClient, Duration requestTimeout) {
        this(httpClient, requestTimeout, PayerExchangeListener.NOOP);
    }

    public OAuth2TokenClient(HttpClient httpClient, Duration requestTimeout, PayerExchangeListener exchangeListener) {
        this(httpClient, Clock.systemUTC(), requestTimeout, exchangeListener);
    }

    OAuth2TokenClient(HttpClient httpClient, Clock clock) {
        this(httpClient, clock, CdsHooksClient.DEFAULT_REQUEST_TIMEOUT, PayerExchangeListener.NOOP);
    }

    private OAuth2TokenClient(HttpClient httpClient, Clock clock, Duration requestTimeout,
                              PayerExchangeListener exchangeListener) {
        this.fetcher = new TokenFetcher(clock, new JwtSigner(clock), requestTimeout, exchangeListener);
        this.httpClient = EndpointUrls.requireNoRedirects(Objects.requireNonNull(httpClient, "httpClient"));
    }

    /** Starts a token client that sends its requests with {@code httpClient}, which must not follow redirects. */
    public static Builder builder(HttpClient httpClient) {
        return new Builder(EndpointUrls.requireNoRedirects(Objects.requireNonNull(httpClient, "httpClient")));
    }

    /**
     * Settings for an {@link OAuth2TokenClient}. Each method checks its argument at once. A built client keeps
     * the settings it was built with, so a builder may be changed and used again. Not thread safe.
     */
    public static final class Builder {
        private final HttpClient httpClient;
        private Duration requestTimeout = CdsHooksClient.DEFAULT_REQUEST_TIMEOUT;
        private PayerExchangeListener exchangeListener = PayerExchangeListener.NOOP;

        private Builder(HttpClient httpClient) {
            this.httpClient = httpClient;
        }

        /** The longest one token request may take; {@link CdsHooksClient#DEFAULT_REQUEST_TIMEOUT} by default. */
        public Builder requestTimeout(Duration requestTimeout) {
            Objects.requireNonNull(requestTimeout, "requestTimeout");
            if (requestTimeout.isNegative() || requestTimeout.isZero()) {
                throw new IllegalArgumentException("requestTimeout must be positive");
            }
            this.requestTimeout = requestTimeout;
            return this;
        }

        /** Told about each token request, redacted; none by default. */
        public Builder exchangeListener(PayerExchangeListener exchangeListener) {
            this.exchangeListener = Objects.requireNonNull(exchangeListener, "exchangeListener");
            return this;
        }

        public OAuth2TokenClient build() {
            return new OAuth2TokenClient(httpClient, requestTimeout, exchangeListener);
        }
    }

    /** Returns a cached, unexpired token if one exists; otherwise fetches a new one. */
    public String fetchAccessToken(ConnectionRecord record, String secret) {
        return fetchAccessToken(httpClient, record, secret);
    }

    /**
     * Same as {@link #fetchAccessToken(ConnectionRecord, String)}, over a specific
     * client, e.g. one configured for mutual TLS to the token endpoint.
     *
     * @param secret the client secret, or the PEM private key for {@code OAUTH2_PRIVATE_KEY_JWT}
     */
    public String fetchAccessToken(HttpClient client, ConnectionRecord record, String secret) {
        return fetchAccessToken(client, record, () -> secret);
    }

    /**
     * Same as {@link #fetchAccessToken(HttpClient, ConnectionRecord, String)}, but
     * resolves the secret only when a token request is actually sent. Calls served
     * from the cache, and callers that join another caller's in-flight fetch, never
     * invoke {@code secret}. Whatever {@code secret} throws, an undeclared checked
     * exception too, fails that fetch for every caller waiting on it (#284).
     *
     * <p>{@code secret} and the exchange listener run inside the fetch. If one of them asks for a token whose
     * fetch cannot finish until it returns, that nested call throws a {@link RouterException} instead of
     * waiting forever (#267).
     *
     * @param secret supplies the client secret, or the PEM private key for {@code OAUTH2_PRIVATE_KEY_JWT}
     */
    public String fetchAccessToken(HttpClient client, ConnectionRecord record, Supplier<String> secret) {
        return fetcher.fetchAccessToken(client, record, secret, 1);
    }

    /**
     * @param attempt the attempt number the exchange listener is told
     * @deprecated use {@link #fetchAccessToken(HttpClient, ConnectionRecord, String)}; {@code attempt} is the SDK's own retry counter. Removed before 1.0.
     */
    @Deprecated(forRemoval = true)
    public String fetchAccessToken(HttpClient client, ConnectionRecord record, String secret, int attempt) {
        return fetcher.fetchAccessToken(client, record, () -> secret, attempt);
    }

    /**
     * @param attempt the attempt number the exchange listener is told
     * @deprecated use {@link #fetchAccessToken(HttpClient, ConnectionRecord, Supplier)}; {@code attempt} is the SDK's own retry counter. Removed before 1.0.
     */
    @Deprecated(forRemoval = true)
    public String fetchAccessToken(HttpClient client, ConnectionRecord record, Supplier<String> secret, int attempt) {
        return fetcher.fetchAccessToken(client, record, secret, attempt);
    }

    /**
     * Always sends one token request and returns the token it earns, for a caller that must prove the
     * credential works now ({@code CdsHooksClient.verify}, #218). Neither reads nor changes the cache, and
     * neither joins nor detaches an in-flight fetch: a failure leaves a cached token in place.
     *
     * @param secret supplies the client secret, or the PEM private key for {@code OAUTH2_PRIVATE_KEY_JWT}
     */
    public String exchangeFreshToken(HttpClient client, ConnectionRecord record, Supplier<String> secret) {
        return fetcher.exchangeFreshToken(client, record, secret, 1);
    }

    /**
     * @param attempt the attempt number the exchange listener is told
     * @deprecated use {@link #exchangeFreshToken(HttpClient, ConnectionRecord, Supplier)}; {@code attempt} is the SDK's own retry counter. Removed before 1.0.
     */
    @Deprecated(forRemoval = true)
    public String exchangeFreshToken(HttpClient client, ConnectionRecord record, Supplier<String> secret, int attempt) {
        return fetcher.exchangeFreshToken(client, record, secret, attempt);
    }

    /** Drops any cached token for this connection, e.g. after the payer returns 401. */
    public void invalidate(ConnectionRecord record) {
        fetcher.invalidate(record);
    }
}
