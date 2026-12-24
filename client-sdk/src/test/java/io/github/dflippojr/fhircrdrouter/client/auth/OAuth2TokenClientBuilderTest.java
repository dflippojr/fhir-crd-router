package io.github.dflippojr.fhircrdrouter.client.auth;

import io.github.dflippojr.fhircrdrouter.client.PayerCallException;
import io.github.dflippojr.fhircrdrouter.client.PayerExchange;
import io.github.dflippojr.fhircrdrouter.client.testsupport.LoopbackPayer;
import io.github.dflippojr.fhircrdrouter.client.testsupport.LoopbackPayer.Reply;
import io.github.dflippojr.fhircrdrouter.client.testsupport.TestRecords;
import io.github.dflippojr.fhircrdrouter.core.ConnectionRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link OAuth2TokenClient#builder} and the methods without an attempt number (#232). */
class OAuth2TokenClientBuilderTest {

    private final HttpClient http = HttpClient.newHttpClient();
    private final LoopbackPayer payer = new LoopbackPayer();
    private final ConnectionRecord record = TestRecords.oauth2(payer).build();
    private final List<PayerExchange> exchanges = new ArrayList<>();

    @AfterEach
    void stop() {
        payer.close();
    }

    @Test
    void theListenerIsToldTheAttemptTheCallerMeans() {
        payer.on("/token", new Reply(200, "{\"access_token\":\"token\"}"));
        OAuth2TokenClient tokens = OAuth2TokenClient.builder(http).exchangeListener(exchanges::add).build();

        assertEquals("token", tokens.fetchAccessToken(record, "secret"));
        assertEquals("token", tokens.fetchAccessToken(http, record, "secret"));
        assertEquals("token", tokens.fetchAccessToken(http, record, () -> "secret"));
        assertEquals("token", tokens.exchangeFreshToken(http, record, () -> "secret"));
        deprecatedCalls(tokens);

        assertEquals(List.of(1, 1, 1, 1, 2, 3, 4), exchanges.stream().map(PayerExchange::attempt).toList());
    }

    @SuppressWarnings("removal")
    private void deprecatedCalls(OAuth2TokenClient tokens) {
        assertEquals("token", tokens.fetchAccessToken(http, record, "secret", 2));
        assertEquals("token", tokens.fetchAccessToken(http, record, () -> "secret", 3));
        assertEquals("token", tokens.exchangeFreshToken(http, record, () -> "secret", 4));
    }

    @Test
    void theRequestTimeoutTakesEffect() {
        CountDownLatch release = new CountDownLatch(1);
        payer.on("/token", request -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Reply.empty(500);
        });
        OAuth2TokenClient tokens = OAuth2TokenClient.builder(http).requestTimeout(Duration.ofMillis(200)).build();
        try {
            PayerCallException failure = assertThrows(PayerCallException.class,
                    () -> tokens.fetchAccessToken(record, "secret"));
            assertTrue(failure.timedOut(), failure.getMessage());
        } finally {
            release.countDown();
        }
    }

    @Test
    void refusesWhatTheConstructorsRefuse() {
        assertThrows(NullPointerException.class, () -> OAuth2TokenClient.builder(null));
        HttpClient following = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS).build();
        assertThrows(IllegalArgumentException.class, () -> OAuth2TokenClient.builder(following));
        OAuth2TokenClient.Builder builder = OAuth2TokenClient.builder(http);
        assertThrows(NullPointerException.class, () -> builder.requestTimeout(null));
        assertThrows(IllegalArgumentException.class, () -> builder.requestTimeout(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> builder.requestTimeout(Duration.ofSeconds(-1)));
        assertThrows(NullPointerException.class, () -> builder.exchangeListener(null));
    }

    /** {@code attempt} is the SDK's own retry counter: only deprecated methods still take it. */
    @Test
    void noSupportedMethodTakesAnAttempt() {
        List<String> taking = Arrays.stream(OAuth2TokenClient.class.getMethods())
                .filter(method -> Modifier.isPublic(method.getModifiers()))
                .filter(method -> !method.isAnnotationPresent(Deprecated.class))
                .filter(method -> method.getDeclaringClass() == OAuth2TokenClient.class)
                .filter(method -> Arrays.asList(method.getParameterTypes()).contains(int.class))
                .map(Method::toString).toList();
        assertEquals(List.of(), taking);
    }
}
