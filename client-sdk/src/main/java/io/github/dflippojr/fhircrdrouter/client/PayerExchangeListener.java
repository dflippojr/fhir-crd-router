package io.github.dflippojr.fhircrdrouter.client;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * Receives redacted exchanges synchronously, in send order. Implementations must be thread safe when sharing a client.
 *
 * <p>A listener must not call the client it is registered on. It runs inside the call it is told about, so on a
 * {@link PayerCallPhase#TOKEN} exchange the token is still being fetched, and a nested call that needs that token
 * fails with a {@link io.github.dflippojr.fhircrdrouter.core.RouterException} instead of waiting for itself. A
 * listener must not wait for another thread that makes such a call either: the client cannot detect that, and
 * both threads would wait forever.
 */
@FunctionalInterface
public interface PayerExchangeListener {
    PayerExchangeListener NOOP = exchange -> { };

    /** Listener exceptions are ignored so diagnostics cannot change the payer call's result. */
    void onExchange(PayerExchange exchange);

    /**
     * Adapts a consumer of {@link PayerExchangeMetadata} so it never sees raw payloads, headers,
     * URIs or errors. Consumer exceptions are ignored like any other listener's.
     */
    static PayerExchangeListener metadataOnly(Consumer<PayerExchangeMetadata> consumer) {
        Objects.requireNonNull(consumer, "consumer");
        return exchange -> consumer.accept(PayerExchangeMetadata.from(exchange));
    }
}
