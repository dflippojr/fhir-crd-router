package io.github.dflippojr.fhircrdrouter.client.internal;

import io.github.dflippojr.fhircrdrouter.client.EndpointUrlException;
import io.github.dflippojr.fhircrdrouter.client.PayerCallException;
import io.github.dflippojr.fhircrdrouter.core.RouterException;
import io.github.dflippojr.fhircrdrouter.core.audit.AuditPersistenceException;

import java.lang.reflect.Modifier;
import java.net.URI;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The per-call redaction context for the EHR's {@code fhirAuthorization} token
 * (<a href="https://cds-hooks.hl7.org/2.0/#passing-the-access-token-to-the-cds-service">CDS Hooks 2.0,
 * Passing the Access Token to the CDS Service</a>), #164.
 *
 * <p>A hook call opens one when it starts, from the request it was given, and it stays current on the
 * calling thread until the call returns. Every exposure boundary reads it: {@link ExchangeSender} for each
 * listener exchange of every phase (HOOK, and TOKEN including a re-authentication after a 401), the payer
 * call loop ({@code PayerCallLoop}) for the body and headers a failed HOOK response leaves in its exception, the
 * token client for error bodies, and {@link #call} for everything a hook call throws. All of an
 * SDK call's sends and listener callbacks run on the calling thread, so a thread-local context reaches
 * the token client without changing its API. The redaction itself is {@link SecretScrubber}'s, which
 * takes the token as a parameter and never reads this context.
 */
public final class EhrRedaction {
    /** No EHR token: nothing to redact. */
    public static final EhrRedaction NONE = new EhrRedaction(null);
    private static final ThreadLocal<EhrRedaction> CURRENT = new ThreadLocal<>();

    private final String token;

    private EhrRedaction(String token) {
        this.token = token;
    }

    /** The context for {@code token}; {@link #NONE} if it is null or empty. */
    public static EhrRedaction of(String token) {
        return token == null || token.isEmpty() ? NONE : new EhrRedaction(token);
    }

    /** The context of the call running on this thread, or {@link #NONE}. */
    public static EhrRedaction current() {
        EhrRedaction current = CURRENT.get();
        return current == null ? NONE : current;
    }

    /** The token to redact, or null. */
    public String token() {
        return token;
    }

    /** Makes this the current context on this thread until the scope closes. Scopes nest. */
    public Scope open() {
        EhrRedaction previous = CURRENT.get();
        CURRENT.set(this);
        return () -> {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        };
    }

    /** An open context; closing it restores the one before. */
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    /** Runs a hook call in this context. Whatever it throws leaves as {@link #redacted} has it. */
    public <T> T call(Supplier<T> body) {
        try (Scope ignored = open()) {
            return body.get();
        } catch (Throwable t) {
            if (token == null) {
                throw t;
            }
            Throwable safe = redacted(t);
            if (safe instanceof Error error) {
                throw error;
            }
            throw (RuntimeException) safe;
        }
    }

    /**
     * {@code error} as it may leave a call that carries an EHR token, whatever was thrown. With no token this is
     * {@code error} itself. Otherwise it is a {@link RuntimeException} or an {@link Error}:
     * <ul>
     * <li>for a {@code RuntimeException}, what {@link #exception} returns;
     * <li>for an {@code Error}, a fresh copy built by the same rules, which is an {@code Error} too: callers and
     *     frameworks treat one differently. {@link AssertionError} and a public {@code java.*} class with a public
     *     {@code (String)} constructor keep their class; any other becomes a plain {@code Error} whose message
     *     names it;
     * <li>for a checked exception, which only code that does not declare it can throw here, a
     *     {@link RouterException} whose message names it.
     * </ul>
     * If the text of {@code error} cannot be read, only its class is named.
     */
    public Throwable redacted(Throwable error) {
        if (token == null) {
            return error;
        }
        try {
            if (error instanceof RuntimeException unchecked) {
                return exception(unchecked);
            }
            String message = text(error.getMessage()) + causes(error);
            Throwable same = error instanceof Error ? sameType(error.getClass(), message) : null;
            Throwable safe = same != null ? same : named(error, message);
            safe.setStackTrace(SecretScrubber.safeFrames(error.getStackTrace(), token));
            return showsAnywhere(safe) ? classOnly(error) : safe;
        } catch (Throwable unreadable) {
            // The message is the thrower's own code, and may throw text of its own.
            return classOnly(error);
        }
    }

    private static Throwable classOnly(Throwable error) {
        Throwable safe = named(error, SecretScrubber.MARKER);
        safe.setStackTrace(new StackTraceElement[0]);
        return safe;
    }

    /** A plain {@link Error} for an error and a {@link RouterException} for anything else, naming its class. */
    private static Throwable named(Throwable error, String message) {
        String text = error.getClass().getName() + ": " + message;
        return error instanceof Error ? new Error(text) : new RouterException(text);
    }

    /** {@code text} with the token removed; the whole text becomes the marker if a spelling survives. */
    public String text(String text) {
        return token == null ? text : SecretScrubber.clean(text, token);
    }

    /**
     * {@code error} as it may leave a call that carries an EHR token. With no token this is
     * {@code error} itself. Otherwise it is always a fresh exception, whether or not the original's text
     * shows the token, because an exception can reference the token through more than its text (a
     * parser's path back to the request it was writing, say). The copy is built only from the
     * original's message with the token removed, the class names of its causes ({@code (cause: <class>)};
     * their messages are left out), its class, and its stack frames with the token
     * removed from any frame that names it. It has <b>no cause and no suppressed exceptions</b>. Its
     * class is the original's: {@link PayerCallException} keeps phase, payer, status,
     * {@link PayerCallException#timedOut()}, the redacted body and kept headers, and the URI with the
     * token replaced; {@link EndpointUrlException} keeps field, payer and problem; any other public JDK
     * or SDK class with a public {@code (String)} constructor is rebuilt with the message. Any other
     * class (a caller's own, or one without such a constructor) becomes a {@link RouterException} whose
     * message names it. A copy that would still show the token (a payer id naming it, say) becomes a
     * {@link RouterException} naming only the original class, with no stack frames. The one exception
     * returned as is: an {@link AuditPersistenceException} with no cause or suppressed exceptions, which
     * callers must receive by type and which holds only a fixed message, an operation state and ids.
     */
    public RuntimeException exception(RuntimeException error) {
        if (token == null) {
            return error;
        }
        if (error instanceof AuditPersistenceException audit && audit.getCause() == null
                && audit.getSuppressed().length == 0 && !SecretScrubber.mentions(audit, token)) {
            // Callers must see this type to stop and report audit failures, and core builds it from an
            // audit event only: a fixed message, an operation state and two ids, never a cause.
            return audit;
        }
        RuntimeException safe = copy(error);
        safe.setStackTrace(SecretScrubber.safeFrames(error.getStackTrace(), token));
        if (showsAnywhere(safe)) {
            safe = (RuntimeException) classOnly(error);
        }
        return safe;
    }

    private RuntimeException copy(RuntimeException error) {
        if (error instanceof PayerCallException failure) {
            return copy(failure);
        }
        if (error instanceof EndpointUrlException url) {
            return new EndpointUrlException(text(url.field()), url.payerId(), text(url.problem()) + causes(url));
        }
        String message = text(error.getMessage()) + causes(error);
        Throwable same = sameType(error.getClass(), message);
        return (RuntimeException) (same != null ? same : named(error, message));
    }

    /**
     * A new exception of {@code type} with only {@code message}, for a public JDK or SDK class with a
     * public {@code (String)} constructor, or {@link AssertionError}; null for anything else (a caller's own
     * exception class, whose constructor this does not run, or a class with no such constructor).
     */
    private static Throwable sameType(Class<? extends Throwable> type, String message) {
        if (type == AssertionError.class) {
            return new AssertionError(message);
        }
        String name = type.getName();
        boolean known = name.startsWith("java.") || name.startsWith("io.github.dflippojr.fhircrdrouter.");
        if (!known || !Modifier.isPublic(type.getModifiers())) {
            return null;
        }
        try {
            return type.getConstructor(String.class).newInstance(message);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private PayerCallException copy(PayerCallException failure) {
        if (failure.statusCode().isEmpty()) {
            return PayerCallException.transport(text(failure.getMessage()) + causes(failure), failure.phase(),
                    failure.payerId(), uri(failure.uri()), failure.timedOut());
        }
        String message = String.valueOf(failure.getMessage());
        // PayerCallException is final and its message is always the prefix followed by its body.
        String body = failure.responseBody();
        String prefix = message.substring(0, message.length() - body.length());
        String safeBody = SecretScrubber.redactResponse(body, token);
        URI uri = uri(failure.uri());
        return new PayerCallException(text(prefix), failure.phase(), failure.payerId(), uri,
                SecretScrubber.status(failure.statusCode().getAsInt(),
                        SecretScrubber.redactHeaders(failure.responseHeaders(), token), uri),
                safeBody == null ? SecretScrubber.MARKER : safeBody);
    }

    /**
     * The cause chain as class names only: {@code " (cause: <class>)"} for each. Cause messages are left
     * out: a credential provider's can describe secret material, and a parser's can quote the payer.
     */
    private String causes(Throwable error) {
        StringBuilder out = new StringBuilder();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = error.getCause(); t != null && seen.add(t); t = t.getCause()) {
            out.append(" (cause: ").append(text(t.getClass().getName())).append(')');
        }
        return out.toString();
    }

    /**
     * {@code uri} with the token replaced by {@code REDACTED}; null if it still shows (percent-encoded,
     * say) or the replacement is not a valid URI.
     */
    private URI uri(URI uri) {
        if (!SecretScrubber.uriShows(uri, token)) {
            return uri;
        }
        URI replaced;
        try {
            replaced = URI.create(uri.toString().replace(token, "REDACTED"));
        } catch (IllegalArgumentException e) {
            return null;
        }
        return SecretScrubber.uriShows(replaced, token) ? null : replaced;
    }

    private boolean showsAnywhere(Throwable error) {
        // Every message, string form, stack frame and PayerCallException field in the cause and suppressed chain.
        return SecretScrubber.mentions(error, token);
    }
}
