package io.github.dflippojr.fhircrdrouter.core;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #231: a newer version can write a field this version does not know with a native YAML type id (a polymorphic
 * {@code @JsonTypeInfo} property: {@code futurePolicy: !<limit>}). This version keeps the entry as invalid, but
 * its writer cannot keep the type id, and a newer reader cannot read the field without it. So an older writer's
 * save over such an entry refuses, its write to another entry keeps the entry's text (#239), and the newer reader
 * still reads the file.
 */
class NativeTypeIdRoundTripTest {

    /** A newer version's model: polymorphic fields whose type id YAML carries natively, as a tag. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
    @JsonSubTypes(@JsonSubTypes.Type(value = Limit.class, name = "limit"))
    interface Policy { }

    record Limit(int count) implements Policy { }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
    @JsonSubTypes(@JsonSubTypes.Type(value = Steps.class, name = "steps"))
    interface Plan { }

    @JsonFormat(shape = JsonFormat.Shape.ARRAY)
    @JsonPropertyOrder({"first", "second"})
    record Steps(int first, int second) implements Plan { }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
    @JsonSubTypes(@JsonSubTypes.Type(value = Code.class, name = "code"))
    interface Ref { }

    record Code(@JsonValue String value) implements Ref {
        @JsonCreator
        Code { }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record NewerConnection(String payerId, Policy futurePolicy, Plan futurePlan, Ref futureRef) { }

    private static final ObjectMapper NEWER = new ObjectMapper(new YAMLFactory());

    private static final String OK_ENTRY = InvalidEntryIsolationTest.OK_ENTRY;

    private static String newerEntry(String field) {
        return """
                - payerId: "PAYER-NEWER"
                  environment: "PRODUCTION"
                  baseUrl: "https://newer.example/r4"
                  authType: "NONE"
                """ + field;
    }

    private static ConnectionRecord record(String payerId, Environment environment) {
        return ConnectionRecord.builder().payerId(payerId).environment(environment)
                .baseUrl("https://new.example/r4").authType(AuthType.NONE).build();
    }

    /** The tags below are what the newer writer itself emits for a mapping and a sequence. */
    @Test
    void theNewerWriterTagsAMappingAndASequence() throws Exception {
        String written = NEWER.writeValueAsString(new NewerConnection("P", new Limit(2), new Steps(1, 2), null));

        assertTrue(written.contains("futurePolicy: !<limit>\n  count: 2"), written);
        assertTrue(written.contains("futurePlan: !<steps>\n- 1\n- 2"), written);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "tagged mapping  | '  futurePolicy: !<limit>\n    count: 2\n'          | futurePolicy",
            "tagged sequence | '  futurePlan: !<steps>\n  - 1\n  - 2\n'            | futurePlan",
            "tagged string   | '  futureRef: !<code> abc\n'                        | futureRef",
            "nested tag      | '  futureList:\n  - {futurePolicy: !<limit> {count: 2}}\n' | futureList[0].futurePolicy",
    })
    void anOlderWriterKeepsTheTypeIdForTheNewerReader(String name, String field, String path,
                                                      @TempDir Path dir) throws Exception {
        Path file = dir.resolve("connections.yaml");
        Files.writeString(file, newerEntry(field.replace("\\n", "\n")) + OK_ENTRY);
        String text = Files.readString(file);
        byte[] bytes = Files.readAllBytes(file);
        NewerConnection[] before = NEWER.readValue(bytes, NewerConnection[].class);
        FileBasedConnectionStore store = new FileBasedConnectionStore(file);
        assertEquals(List.of("PAYER-OK"), store.findAll().stream().map(ConnectionRecord::payerId).toList());

        RouterException onItself = assertThrows(RouterException.class,
                () -> store.save(record("PAYER-NEWER", Environment.PRODUCTION)));
        assertTrue(onItself.getMessage()
                .contains("entry 0 (payerId=PAYER-NEWER environment=PRODUCTION), field " + path), onItself.getMessage());
        assertArrayEquals(bytes, Files.readAllBytes(file));

        store.save(record("PAYER-NEW", Environment.SANDBOX));
        assertTrue(Files.readString(file).startsWith(text + "- payerId: \"PAYER-NEW\"\n"), Files.readString(file));
        assertEquals(List.of(before),
                List.of(NEWER.readValue(Files.readAllBytes(file), NewerConnection[].class)).subList(0, 2));

        store.delete("PAYER-NEW", Environment.SANDBOX);
        store.delete("PAYER-OK", Environment.PRODUCTION);
        assertEquals(text.substring(0, text.length() - OK_ENTRY.length()), Files.readString(file));
        assertEquals(before[0], NEWER.readValue(Files.readAllBytes(file), NewerConnection[].class)[0]);
    }

    /**
     * YAML's own standard tags (!!map, !!seq, !!str) are not type ids, but they are explicit tags, which the
     * generator cannot keep either: only a plain tree is written anew (#231, owner decision: allowlist). A write to
     * another entry keeps them (#239).
     */
    @Test
    void standardTagsAreKeptOrRefusedToo(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("connections.yaml");
        Files.writeString(file, newerEntry("  futureMap: !!map {a: 1}\n  futureSeq: !!seq [1]\n  futureText: !!str x\n")
                + OK_ENTRY);
        byte[] bytes = Files.readAllBytes(file);
        FileBasedConnectionStore store = new FileBasedConnectionStore(file);

        RouterException e = assertThrows(RouterException.class,
                () -> store.save(record("PAYER-NEWER", Environment.PRODUCTION)));

        for (String field : List.of("futureMap", "futureSeq", "futureText")) {
            assertTrue(e.getMessage().contains("entry 0 (payerId=PAYER-NEWER environment=PRODUCTION), field " + field),
                    e.getMessage());
        }
        assertArrayEquals(bytes, Files.readAllBytes(file));

        store.delete("PAYER-OK", Environment.PRODUCTION);
        assertEquals(new String(bytes, StandardCharsets.UTF_8).replace(OK_ENTRY, ""), Files.readString(file));
        assertEquals(1, new FileBasedConnectionStore(file).invalidEntries().size());
    }

    /**
     * An entry tagged as a whole still binds (the record has no polymorphic type), but the generator cannot keep its
     * tag: a save over the entry itself refuses and names it. A save of another payer keeps the entry (#239).
     */
    @Test
    void anEntryTaggedAsAWholeIsKeptOrRefused(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("connections.yaml");
        Files.writeString(file, """
                - !<newer>
                  payerId: "PAYER-T"
                  environment: "PRODUCTION"
                  baseUrl: "https://t.example/r4"
                  authType: "NONE"
                """ + OK_ENTRY);
        byte[] bytes = Files.readAllBytes(file);
        FileBasedConnectionStore store = new FileBasedConnectionStore(file);
        assertEquals("https://t.example/r4", new PayerRouter(store).resolve("PAYER-T").baseUrl());

        RouterException onItself = assertThrows(RouterException.class,
                () -> store.save(record("PAYER-T", Environment.PRODUCTION)));

        assertTrue(onItself.getMessage().contains("entry 0 (payerId=PAYER-T environment=PRODUCTION), the entry itself"),
                onItself.getMessage());
        assertArrayEquals(bytes, Files.readAllBytes(file));

        store.save(record("PAYER-NEW", Environment.SANDBOX));
        assertTrue(Files.readString(file).startsWith(new String(bytes, StandardCharsets.UTF_8)), Files.readString(file));
        assertEquals("https://t.example/r4", new PayerRouter(new FileBasedConnectionStore(file)).resolve("PAYER-T").baseUrl());
    }

    /** Deleting the entry that holds the type id is still allowed: nothing of it is rewritten. */
    @Test
    void theEntryWithATypeIdCanStillBeDeleted(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("connections.yaml");
        Files.writeString(file, newerEntry("  futurePolicy: !<limit>\n    count: 2\n") + OK_ENTRY);
        FileBasedConnectionStore store = new FileBasedConnectionStore(file);

        store.delete("PAYER-NEWER", Environment.PRODUCTION);

        assertEquals(List.of(), new FileBasedConnectionStore(file).invalidEntries());
    }
}
