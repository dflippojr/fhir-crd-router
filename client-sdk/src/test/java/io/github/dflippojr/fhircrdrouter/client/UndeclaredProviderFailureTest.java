package io.github.dflippojr.fhircrdrouter.client;

import io.github.dflippojr.fhircrdrouter.client.CredentialLookup.CredentialReadException;
import io.github.dflippojr.fhircrdrouter.client.testsupport.LoopbackPayer;
import io.github.dflippojr.fhircrdrouter.client.testsupport.TestRecords;
import io.github.dflippojr.fhircrdrouter.core.AuthType;
import io.github.dflippojr.fhircrdrouter.core.ConnectionRecord;
import io.github.dflippojr.fhircrdrouter.core.CredentialProvider;
import io.github.dflippojr.fhircrdrouter.core.RouterException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOError;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A credential provider can throw what {@link CredentialProvider#resolve} does not declare: Java checks declared
 * exceptions only at compile time, and Kotlin, Groovy and Lombok's {@code @SneakyThrows} do not. A checked
 * exception is a failed read like any other, and everything a hook call throws is a fresh copy.
 */
class UndeclaredProviderFailureTest {

    private static final String EHR_TOKEN = "SyntheticEhrTokenProvider";
    private static final String TEXT = "provider text " + EHR_TOKEN;

    private final LoopbackPayer payer = new LoopbackPayer();

    @AfterEach
    void stop() {
        Thread.interrupted();
        payer.close();
    }

    /** A {@link Throwable} that is no {@link Error} is checked too, also when it is no {@link Exception}. */
    static Stream<Throwable> checked() {
        return Stream.of(new IOException(TEXT), new InterruptedException(TEXT), new Exception(TEXT),
                new Throwable(TEXT));
    }

    @ParameterizedTest
    @MethodSource("checked")
    void checkedExceptionIsAReadFailure(Throwable thrown) {
        ConnectionRecord record = TestRecords.apiKey(payer).build();
        CdsHooksClient client = client(thrown);

        for (Executable call : List.<Executable>of(() -> client.discoverServices(record),
                () -> client.discoverServicesRaw(record),
                () -> client.callHook(record, "service", request()),
                () -> client.callHookRaw(record, "service", request()))) {
            CredentialReadException failure = assertThrows(CredentialReadException.class, call);
            assertEquals("Failed to read credential for ref=" + record.credentialRef() + " (payerId="
                    + record.payerId() + ")", failure.getMessage());
            assertSame(thrown, failure.getCause());
            // An interrupted provider leaves the thread interrupted, as an interrupted payer call does.
            assertEquals(thrown instanceof InterruptedException, Thread.interrupted());
        }
    }

    @ParameterizedTest
    @MethodSource("checked")
    void verifyReportsACheckedException(Throwable thrown) {
        for (AuthType authType : AuthType.values()) {
            if (authType == AuthType.NONE) {
                continue;
            }
            ConnectionVerification report = client(thrown).verify(TestRecords.forAuth(authType, payer).build());

            assertEquals("credential could not be read: " + thrown.getClass().getSimpleName(),
                    report.failureReason());
            assertEquals(authType.usesOAuth2Token() ? PayerCallPhase.TOKEN : PayerCallPhase.DISCOVERY,
                    report.failurePhase().orElseThrow());
        }
        ConnectionVerification mtls = client(thrown).verify(TestRecords.none(payer).mtlsCredentialRef("cert").build());
        assertEquals(PayerCallPhase.DISCOVERY, mtls.failurePhase().orElseThrow());
    }

    /** Everything a provider can throw, with the type a hook call throws in its place. */
    enum Thrown {
        CHECKED(new IOException(TEXT), RouterException.class),
        BARE_THROWABLE(new Throwable(TEXT), RouterException.class),
        ASSERTION(new AssertionError(TEXT), AssertionError.class),
        LINKAGE(new NoClassDefFoundError(TEXT), NoClassDefFoundError.class),
        NO_STRING_CONSTRUCTOR(new IOError(new IOException(TEXT)), Error.class),
        OWN_ERROR(new OwnError(TEXT), Error.class),
        IN_THE_CAUSE(new Error("clean", new IOException(TEXT)), Error.class),
        NO_READABLE_MESSAGE(new Unreadable(), Error.class);

        private final Throwable thrown;
        private final Class<? extends Throwable> replacement;

        Thrown(Throwable thrown, Class<? extends Throwable> replacement) {
            this.thrown = thrown;
            this.replacement = replacement;
        }
    }

    @ParameterizedTest
    @EnumSource
    void hookCallThrowsAFreshCopy(Thrown kind) {
        ConnectionRecord record = TestRecords.apiKey(payer).build();
        CdsHooksClient client = client(kind.thrown);
        CdsHookRequest request = request().withFhirServer("https://ehr.example.org/fhir",
                new CdsHookRequest.FhirAuthorization(EHR_TOKEN, "Bearer", 300, "patient/Patient.read", "payer-client"));

        for (Executable call : List.<Executable>of(() -> client.callHook(record, "service", request),
                () -> client.callHookRaw(record, "service", request))) {
            Throwable failure = assertThrows(Throwable.class, call);
            assertEquals(kind.replacement, failure.getClass());
            assertNull(failure.getCause());
            assertEquals(0, failure.getSuppressed().length);
            assertFalse(printed(failure).contains(EHR_TOKEN), printed(failure));
        }
    }

    /** Without a {@code fhirAuthorization} nothing is replaced, so an {@link Error} stays the one that was thrown. */
    @Test
    void errorIsUnchangedWithoutAnEhrToken() {
        ConnectionRecord record = TestRecords.apiKey(payer).build();
        OwnError thrown = new OwnError("synthetic");

        assertSame(thrown, assertThrows(OwnError.class, () -> client(thrown).callHook(record, "service", request())));
        assertSame(thrown, assertThrows(OwnError.class, () -> client(thrown).discoverServices(record)));
    }

    private static CdsHookRequest request() {
        return new CdsHookRequest("order-sign", "instance", Map.of("patientId", "pat-1"), Map.of());
    }

    private static CdsHooksClient client(Throwable thrown) {
        return new CdsHooksClient(new CredentialProvider() {
            @Override
            public Optional<String> resolve(String credentialRef) {
                throw undeclared(thrown);
            }

            @Override
            public void put(String credentialRef, String secretValue) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void remove(String credentialRef) {
                throw new UnsupportedOperationException();
            }
        });
    }

    /** Throws {@code t} without declaring it: the cast is erased, so nothing checks it at run time. */
    @SuppressWarnings("unchecked")
    private static <E extends Throwable> E undeclared(Throwable t) throws E {
        throw (E) t;
    }

    private static String printed(Throwable error) {
        StringWriter out = new StringWriter();
        error.printStackTrace(new PrintWriter(out));
        return out.toString();
    }

    private static final class OwnError extends Error {
        OwnError(String message) {
            super(message);
        }
    }

    /** Its text cannot be read, and the attempt throws text of its own. */
    private static final class Unreadable extends Error {
        @Override
        public String getMessage() {
            throw new IllegalStateException(TEXT);
        }
    }
}
