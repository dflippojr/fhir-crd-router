package io.github.dflippojr.fhircrdrouter.client;

import io.github.dflippojr.fhircrdrouter.client.testsupport.TestRecords;
import io.github.dflippojr.fhircrdrouter.core.AuthType;
import io.github.dflippojr.fhircrdrouter.core.ConnectionRecord;
import io.github.dflippojr.fhircrdrouter.core.CredentialProvider;
import io.github.dflippojr.fhircrdrouter.core.RouterException;
import io.github.dflippojr.fhircrdrouter.testpayer.Misbehaviour;
import io.github.dflippojr.fhircrdrouter.testpayer.PretendPayer;
import io.github.dflippojr.fhircrdrouter.testpayer.ReceivedRequest;
import io.github.dflippojr.fhircrdrouter.testpayer.Service;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the client does with each way the {@link PretendPayer} can go wrong (#282). The table in
 * {@code test-payer/README.md} says the same in words: change them together.
 */
class PretendPayerMisbehaviourTest {

    private static final CdsHookRequest REQUEST = new CdsHookRequest("order-sign", "instance-1", Map.of(), Map.of());
    /** More than a test should take, for a misbehaviour that must not be waited out. */
    private static final Duration LONG = Duration.ofMinutes(5);

    private final PretendPayer payer = PretendPayer.start();
    private final ConnectionRecord open = record(AuthType.NONE);
    private final ConnectionRecord oauth = record(AuthType.OAUTH2_CLIENT_CREDENTIALS);
    private final CdsHooksClient client = CdsHooksClient.builder(new OneSecret()).build();

    @AfterEach
    void stop() {
        payer.close();
    }

    @Test
    void behaving_discoveryIsValidAndEveryServiceAnswers() {
        ConnectionVerification report = client.verify(open);
        assertTrue(report.ok(), report.toString());

        List<CdsServiceDescriptor> services = client.discoverServices(open);

        assertEquals(6, services.size());
        for (CdsServiceDescriptor service : services) {
            CdsHookResponse response = client.callHook(open, service.id(), REQUEST);
            assertEquals("Pretend payer", response.cards().get(0).source().label());
        }
    }

    @Test
    void slow_theCallTimesOut() {
        payer.misbehave(Misbehaviour.slow(LONG));
        CdsHooksClient impatient = CdsHooksClient.builder(new OneSecret()).requestTimeout(Duration.ofMillis(300)).build();

        PayerCallException error = assertThrows(PayerCallException.class,
                () -> impatient.callHook(open, "order-sign", REQUEST));

        assertTrue(error.timedOut());
        assertTrue(error.statusCode().isEmpty());
        assertEquals(1, payer.hookRequests().size(), "not sent again");
    }

    @Test
    void slow_withinTheTimeoutIsNoFailure() {
        payer.misbehave(Misbehaviour.slow(Duration.ofMillis(50)));

        assertEquals(1, client.callHook(open, "order-sign", REQUEST).cards().size());
    }

    @Test
    void cutOff_theCallFailsWithoutAStatus() {
        payer.misbehave(Misbehaviour.cutOff());

        PayerCallException error = hookFailure(open);

        assertInstanceOf(IOException.class, error.getCause());
        assertFalse(error.timedOut());
        assertTrue(error.statusCode().isEmpty());
        assertEquals(1, payer.hookRequests().size(), "not sent again");
    }

    @Test
    void tooLarge_theCallFailsAndTheLimitItselfIsAccepted() {
        payer.misbehaveOnce(Misbehaviour.tooLarge(CdsHooksClient.MAX_RESPONSE_BYTES + 1L))
                .misbehaveOnce(Misbehaviour.tooLarge(CdsHooksClient.MAX_RESPONSE_BYTES));

        PayerCallException error = hookFailure(open);

        assertEquals("response body is larger than " + CdsHooksClient.MAX_RESPONSE_BYTES + " bytes",
                error.getCause().getMessage());
        assertFalse(error.timedOut());
        assertTrue(error.statusCode().isEmpty());
        assertEquals(1, client.callHook(open, "order-sign", REQUEST).cards().size());
    }

    @Test
    void notJson_theCallFailsAsUnparseable() {
        payer.misbehave(Misbehaviour.notJson());

        for (RouterException error : List.of(
                assertThrows(RouterException.class, () -> client.callHook(open, "order-sign", REQUEST)),
                assertThrows(RouterException.class, () -> client.discoverServices(open)))) {
            assertFalse(error instanceof PayerCallException, "the exchange itself worked");
            assertTrue(error.getMessage().endsWith("returned an unparseable body"), error.getMessage());
        }
    }

    @Test
    void status_theCallFailsWithThatStatus() {
        payer.misbehave(Misbehaviour.status(500));

        PayerCallException error = hookFailure(open);

        assertEquals(OptionalInt.of(500), error.statusCode());
        assertEquals("{\"error\":\"pretend payer answers 500\"}", error.responseBody());
        assertEquals(1, payer.hookRequests().size(), "not sent again");
    }

    @Test
    void retryAfter_isReportedAndNotRetriedByDefault() {
        payer.misbehaveOnce(Misbehaviour.retryAfter(429, Duration.ofSeconds(7)));

        PayerCallException error = hookFailure(open);

        assertTrue(error.isRateLimited());
        assertEquals(Optional.of(Duration.ofSeconds(7)), error.retryAfter());
        assertEquals(1, payer.hookRequests().size());
    }

    @Test
    void retryAfter_isWaitedOutUnderARetryPolicyThatAllowsIt() {
        payer.misbehaveOnce(Misbehaviour.retryAfter(503, Duration.ofSeconds(1)));
        long started = System.nanoTime();

        CdsHookResponse response = patient().callHook(open, "order-sign", REQUEST);

        assertEquals(1, response.cards().size());
        assertEquals(2, payer.hookRequests().size());
        assertTrue(System.nanoTime() - started >= Duration.ofSeconds(1).toNanos(), "did not wait");
    }

    @Test
    void retryAfter_longerThanThePolicyAllowsFailsAtOnce() {
        payer.misbehave(Misbehaviour.retryAfter(503, LONG));

        PayerCallException error = assertThrows(PayerCallException.class,
                () -> patient().callHook(open, "order-sign", REQUEST));

        assertEquals(Optional.of(LONG), error.retryAfter());
        assertEquals(1, payer.hookRequests().size());
    }

    @Test
    void expiredToken_isReplacedAndTheCallWorks() {
        client.callHook(oauth, "order-sign", REQUEST);
        payer.expireTokens();

        assertEquals(1, client.callHook(oauth, "order-sign", REQUEST).cards().size());

        assertEquals(List.of("Bearer synthetic-token-1", "Bearer synthetic-token-1", "Bearer synthetic-token-2"),
                payer.hookRequests().stream().map(ReceivedRequest::authorization).toList());
        assertEquals(2, payer.tokenRequests().size());
    }

    @Test
    void expiredToken_thatCannotBeReplacedFailsTheCall() {
        ConnectionRecord apiKey = record(AuthType.API_KEY);
        client.callHook(apiKey, "order-sign", REQUEST);
        payer.expireTokens();

        assertEquals(OptionalInt.of(401), hookFailure(apiKey).statusCode());

        assertEquals(2, payer.hookRequests().size());
        assertEquals(0, payer.tokenRequests().size());
    }

    @Test
    void refusedToken_isReplacedOnceAndThenTheCallFails() {
        payer.misbehave(Misbehaviour.refuseToken());

        assertEquals(OptionalInt.of(401), hookFailure(oauth).statusCode());

        assertEquals(2, payer.hookRequests().size());
        assertEquals(2, payer.tokenRequests().size());
    }

    @Test
    void redirect_isReportedAndNotFollowed() {
        try (PretendPayer elsewhere = PretendPayer.start()) {
            payer.misbehave(Misbehaviour.redirect(elsewhere.baseUrl() + "/cds-services/order-sign"));

            assertEquals(OptionalInt.of(307), hookFailure(open).statusCode());

            assertEquals(List.of(), elsewhere.received());
        }
    }

    @Test
    void changedServices_showInTheNextDiscoveryAndAServiceThatIsGoneIs404() {
        client.discoverServices(open);
        payer.changeServices(new Service("new-service", "order-sign", "Synthetic",
                Map.of("patient", "Patient/{{context.patientId}}")));

        List<CdsServiceDescriptor> services = client.discoverServices(open);

        assertEquals(List.of("new-service"), services.stream().map(CdsServiceDescriptor::id).toList());
        assertEquals(Map.of("patient", "Patient/{{context.patientId}}"), services.get(0).prefetch());
        assertEquals(1, client.callHook(open, "new-service", REQUEST).cards().size());
        assertEquals(OptionalInt.of(404), hookFailure(open).statusCode());
    }

    @Test
    void secondTry_getsTheOtherAnswerAndNothingOfTheFirst() {
        payer.answer("order-sign", "{\"cards\":[{\"summary\":\"first\",\"indicator\":\"info\"}]}", "{\"cards\":[]}")
                .misbehaveOnce(Misbehaviour.status(502));

        assertEquals(OptionalInt.of(502), hookFailure(open).statusCode());
        assertEquals("first", client.callHook(open, "order-sign", REQUEST).cards().get(0).summary());
        assertEquals(List.of(), client.callHook(open, "order-sign", REQUEST).cards());
    }

    private PayerCallException hookFailure(ConnectionRecord record) {
        PayerCallException error = assertThrows(PayerCallException.class,
                () -> client.callHook(record, "order-sign", REQUEST));
        assertEquals(PayerCallPhase.HOOK, error.phase());
        return error;
    }

    /** A client that waits up to five seconds for a payer that asks it to. */
    private static CdsHooksClient patient() {
        return CdsHooksClient.builder(new OneSecret()).retryPolicy(new RetryPolicy(2, Duration.ofSeconds(5))).build();
    }

    private ConnectionRecord record(AuthType authType) {
        return TestRecords.forAuth(authType, payer.baseUrl()).build();
    }

    private static final class OneSecret implements CredentialProvider {
        @Override
        public Optional<String> resolve(String credentialRef) {
            return Optional.of("synthetic-secret");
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
