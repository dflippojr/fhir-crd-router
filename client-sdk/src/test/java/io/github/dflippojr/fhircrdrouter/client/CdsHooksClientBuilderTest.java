package io.github.dflippojr.fhircrdrouter.client;

import io.github.dflippojr.fhircrdrouter.client.testsupport.LoopbackPayer;
import io.github.dflippojr.fhircrdrouter.client.testsupport.LoopbackPayer.Reply;
import io.github.dflippojr.fhircrdrouter.client.testsupport.TestRecords;
import io.github.dflippojr.fhircrdrouter.core.ConnectionRecord;
import io.github.dflippojr.fhircrdrouter.core.CredentialProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.http.HttpClient;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@link CdsHooksClient#builder}: same defaults and checks as the deprecated constructors (#232). */
class CdsHooksClientBuilderTest {

    private static final Duration SHORT = Duration.ofSeconds(3);
    private static final Reply THROTTLED = new Reply(429, "{}", Map.of("Retry-After", List.of("0")));
    private static final Reply SERVICES = new Reply(200, "{\"services\":[]}");

    private final CredentialProvider credentials = new NoSecrets();
    private final LoopbackPayer payer = new LoopbackPayer();
    private final ConnectionRecord record = TestRecords.none(payer).build();

    @AfterEach
    void stop() {
        payer.close();
    }

    @Test
    @SuppressWarnings("removal")
    void defaultsEqualTheConstructors() {
        Settings built = Settings.of(CdsHooksClient.builder(credentials).build());
        Settings constructed = Settings.of(new CdsHooksClient(credentials));

        for (Settings settings : List.of(built, constructed)) {
            assertEquals(CdsHooksClient.DEFAULT_REQUEST_TIMEOUT, settings.requestTimeout());
            assertEquals(CdsHooksClient.DEFAULT_CONNECT_TIMEOUT, settings.mtlsConnectTimeout());
            assertEquals(Optional.of(CdsHooksClient.DEFAULT_CONNECT_TIMEOUT), settings.httpClient().connectTimeout());
            assertEquals(HttpClient.Redirect.NEVER, settings.httpClient().followRedirects());
            assertSame(PayerExchangeListener.NOOP, settings.listener());
            assertSame(RetryPolicy.NONE, settings.retryPolicy());
            assertNull(settings.trustStore());
        }
        assertArrayEquals(constructed.httpClient().sslParameters().getProtocols(),
                built.httpClient().sslParameters().getProtocols());
        assertArrayEquals(new String[] {"TLSv1.3", "TLSv1.2"}, built.httpClient().sslParameters().getProtocols());
    }

    @Test
    void eachSettingReachesTheClient() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        PayerExchangeListener listener = exchange -> { };
        RetryPolicy policy = new RetryPolicy(2, SHORT);

        Settings settings = Settings.of(CdsHooksClient.builder(credentials).httpClient(http).mtlsTrustStore(trust)
                .requestTimeout(SHORT).connectTimeout(Duration.ofSeconds(2)).exchangeListener(listener)
                .retryPolicy(policy).build());

        assertEquals(new Settings(http, SHORT, Duration.ofSeconds(2), listener, policy, trust), settings);
        assertEquals(Optional.of(SHORT), Settings.of(CdsHooksClient.builder(credentials).connectTimeout(SHORT).build())
                .httpClient().connectTimeout(), "the client the SDK builds gets the connect timeout");
    }

    @Test
    void listenerAndRetryPolicyTakeEffectOnACall() {
        payer.onSequence("/cds-services", THROTTLED, SERVICES);
        List<Integer> statuses = new ArrayList<>();
        CdsHooksClient client = CdsHooksClient.builder(credentials).retryPolicy(new RetryPolicy(2, SHORT))
                .exchangeListener(exchange -> statuses.add(exchange.statusCode().orElseThrow())).build();

        assertEquals(List.of(), client.discoverServices(record));

        assertEquals(List.of(429, 200), statuses);
    }

    @Test
    void refusesWhatTheConstructorsRefuse() {
        assertThrows(NullPointerException.class, () -> CdsHooksClient.builder(null));
        CdsHooksClient.Builder builder = CdsHooksClient.builder(credentials);
        assertThrows(NullPointerException.class, () -> builder.httpClient(null));
        assertThrows(NullPointerException.class, () -> builder.requestTimeout(null));
        assertThrows(NullPointerException.class, () -> builder.connectTimeout(null));
        assertThrows(NullPointerException.class, () -> builder.exchangeListener(null));
        assertThrows(NullPointerException.class, () -> builder.retryPolicy(null));
        for (Duration bad : List.of(Duration.ZERO, Duration.ofMillis(-1))) {
            assertThrows(IllegalArgumentException.class, () -> builder.requestTimeout(bad));
            assertThrows(IllegalArgumentException.class, () -> builder.connectTimeout(bad));
        }
        for (HttpClient.Redirect policy : List.of(HttpClient.Redirect.NORMAL, HttpClient.Redirect.ALWAYS)) {
            HttpClient following = HttpClient.newBuilder().followRedirects(policy).build();
            assertThrows(IllegalArgumentException.class, () -> builder.httpClient(following));
        }
        assertEquals(CdsHooksClient.DEFAULT_REQUEST_TIMEOUT, Settings.of(builder.build()).requestTimeout(),
                "a refused setting changes nothing");
    }

    @Test
    void aBuiltClientDoesNotChangeWithItsBuilder() throws Exception {
        CdsHooksClient.Builder builder = CdsHooksClient.builder(credentials);
        CdsHooksClient first = builder.build();
        Settings before = Settings.of(first);

        CdsHooksClient second = builder.httpClient(HttpClient.newHttpClient()).requestTimeout(SHORT).connectTimeout(SHORT)
                .mtlsTrustStore(KeyStore.getInstance(KeyStore.getDefaultType())).exchangeListener(exchange -> { })
                .retryPolicy(new RetryPolicy(2, SHORT)).build();

        assertNotSame(first, second);
        assertEquals(before, Settings.of(first));
        assertEquals(SHORT, Settings.of(second).requestTimeout());
    }

    /** What a client was built with, read from the private fields that hold it. */
    private record Settings(HttpClient httpClient, Duration requestTimeout, Duration mtlsConnectTimeout,
                            PayerExchangeListener listener, RetryPolicy retryPolicy, KeyStore trustStore) {
        static Settings of(CdsHooksClient client) {
            Object mtls = field(client, "mtlsClients");
            Object loop = field(client, "payerCalls");
            return new Settings((HttpClient) field(mtls, "httpClient"), (Duration) field(loop, "requestTimeout"),
                    (Duration) field(mtls, "connectTimeout"), (PayerExchangeListener) field(loop, "exchangeListener"),
                    (RetryPolicy) field(loop, "retryPolicy"), (KeyStore) field(mtls, "mtlsTrustStore"));
        }

        private static Object field(Object owner, String name) {
            try {
                Field field = owner.getClass().getDeclaredField(name);
                field.setAccessible(true);
                return field.get(owner);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }
    }

    private static final class NoSecrets implements CredentialProvider {
        @Override
        public Optional<String> resolve(String credentialRef) {
            return Optional.empty();
        }

        @Override
        public void put(String credentialRef, String secretValue) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void remove(String credentialRef) {
            throw new UnsupportedOperationException();
        }
    }
}
