package io.github.dflippojr.fhircrdrouter.testpayer;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * One entry of the pretend payer's service list: the fields CDS Hooks 2.0 requires, and the prefetch templates
 * (<a href="https://cds-hooks.hl7.org/2.0/#response">Discovery, Response</a>).
 *
 * @param id the {@code {id}} in {@code {baseUrl}/cds-services/{id}}
 * @param hook the hook the service answers, such as {@code order-sign}
 * @param description what the service does
 * @param prefetch prefetch key to FHIR query template, in the order to list them; empty for none
 */
public record Service(String id, String hook, String description, Map<String, String> prefetch) {

    public Service {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(hook, "hook");
        Objects.requireNonNull(description, "description");
        prefetch = Collections.unmodifiableMap(new LinkedHashMap<>(prefetch));
    }

    /** A service with no prefetch templates. */
    public Service(String id, String hook, String description) {
        this(id, hook, description, Map.of());
    }

    String toJson() {
        String json = "{\"id\":" + quote(id) + ",\"hook\":" + quote(hook) + ",\"description\":" + quote(description);
        if (!prefetch.isEmpty()) {
            json += prefetch.entrySet().stream().map(e -> quote(e.getKey()) + ":" + quote(e.getValue()))
                    .collect(Collectors.joining(",", ",\"prefetch\":{", "}"));
        }
        return json + "}";
    }

    /** {@code text} as a JSON string (RFC 8259, section 7). */
    private static String quote(String text) {
        StringBuilder quoted = new StringBuilder("\"");
        for (char c : text.toCharArray()) {
            if (c == '"' || c == '\\') {
                quoted.append('\\').append(c);
            } else if (c < 0x20) {
                quoted.append(String.format("\\u%04x", (int) c));
            } else {
                quoted.append(c);
            }
        }
        return quoted.append('"').toString();
    }
}
