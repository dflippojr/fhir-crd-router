package io.github.dflippojr.fhircrdrouter.client.crd;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.dflippojr.fhircrdrouter.client.CdsHookRequest;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CrdHookContextTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void orderSignRequestSerializesToCdsHooksShape() throws Exception {
        JsonNode draftOrders = mapper.readTree("""
                {"resourceType":"Bundle","type":"collection","entry":[{"resource":{"resourceType":"ServiceRequest","id":"sr1"}}]}""");
        JsonNode patient = mapper.readTree("""
                {"resourceType":"Patient","id":"p1"}""");

        CdsHookRequest request = CdsHookRequest.of(
                new CrdHookContext.OrderSign("Practitioner/doc1", "p1", null, draftOrders),
                CrdPrefetch.builder().patient(patient).build());
        JsonNode json = mapper.valueToTree(request);

        assertEquals("order-sign", json.get("hook").asText());
        assertFalse(json.get("hookInstance").asText().isBlank());
        assertFalse(json.has("fhirServer"), "null fhirServer should be omitted");
        assertFalse(json.has("fhirAuthorization"));

        JsonNode context = json.get("context");
        assertEquals("Practitioner/doc1", context.get("userId").asText());
        assertEquals("p1", context.get("patientId").asText());
        assertFalse(context.has("encounterId"), "null encounterId should be omitted");
        assertFalse(context.has("hook"), "hook name belongs on the request, not in context");
        assertEquals("sr1", context.at("/draftOrders/entry/0/resource/id").asText());

        assertEquals("Patient", json.at("/prefetch/patient/resourceType").asText());
    }

    @Test
    void fhirAuthorizationUsesSnakeCaseAndDefaultsBearer() {
        CdsHookRequest request = CdsHookRequest.of(
                        new CrdHookContext.EncounterStart("Practitioner/doc1", "p1", "e1"), null)
                .withFhirServer("https://ehr.example/fhir",
                        new CdsHookRequest.FhirAuthorization("abc", null, 300, "patient/*.read", "payer-client"));
        JsonNode json = mapper.valueToTree(request);

        assertEquals("https://ehr.example/fhir", json.get("fhirServer").asText());
        assertEquals("abc", json.at("/fhirAuthorization/access_token").asText());
        assertEquals("Bearer", json.at("/fhirAuthorization/token_type").asText());
        assertEquals(300, json.at("/fhirAuthorization/expires_in").asInt());
        assertFalse(json.has("prefetch"));
    }

    @Test
    void validatesRequiredElementsAndShapes() throws Exception {
        JsonNode bundle = mapper.readTree("{\"resourceType\":\"Bundle\"}");
        JsonNode notBundle = mapper.readTree("{\"resourceType\":\"ServiceRequest\"}");

        assertThrows(IllegalArgumentException.class,
                () -> new CrdHookContext.OrderSign("doc1", "p1", null, bundle), "userId must be Type/id");
        assertThrows(IllegalArgumentException.class,
                () -> new CrdHookContext.OrderSign("Practitioner/doc1", " ", null, bundle));
        assertThrows(IllegalArgumentException.class,
                () -> new CrdHookContext.OrderSign("Practitioner/doc1", "p1", null, notBundle));
        assertThrows(IllegalArgumentException.class,
                () -> new CrdHookContext.OrderSelect("Practitioner/doc1", "p1", null, List.of("sr1"), bundle));
        assertThrows(IllegalArgumentException.class,
                () -> new CrdHookContext.OrderDispatch("p1", List.of(), null, null));
        assertThrows(IllegalArgumentException.class,
                () -> new CrdHookContext.EncounterDischarge("Practitioner/doc1", "p1", null));
    }

    @Test
    void orderDispatchOmitsEmptyTasks() {
        JsonNode json = mapper.valueToTree(new CrdHookContext.OrderDispatch(
                "p1", List.of("ServiceRequest/sr1"), "Organization/lab1", List.of()));

        assertTrue(json.get("dispatchedOrders").isArray());
        assertEquals("Organization/lab1", json.get("performer").asText());
        assertFalse(json.has("fulfillmentTasks"));
    }

    /** order-select lists selections as REQUIRED: https://cds-hooks.org/hooks/order-select/ */
    @Test
    void orderSelectRequiresASelection() throws Exception {
        JsonNode bundle = mapper.readTree("{\"resourceType\":\"Bundle\"}");

        for (List<String> none : Arrays.asList(null, List.<String>of())) {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> new CrdHookContext.OrderSelect("Practitioner/doc1", "p1", null, none, bundle));
            assertTrue(refused.getMessage().contains("selections"), refused.getMessage());
        }

        JsonNode json = mapper.valueToTree(new CrdHookContext.OrderSelect(
                "Practitioner/doc1", "p1", null, List.of("ServiceRequest/sr1"), bundle));
        assertEquals(1, json.get("selections").size());
        assertEquals("ServiceRequest/sr1", json.at("/selections/0").asText());
    }

    @Test
    void orderDispatchOptionalFields() {
        assertThrows(IllegalArgumentException.class,
                () -> new CrdHookContext.OrderDispatch("p1", null, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> new CrdHookContext.OrderDispatch("p1", List.of("ServiceRequest/sr1"), "not-a-reference", null));

        JsonNode json = mapper.valueToTree(new CrdHookContext.OrderDispatch(
                "p1", List.of("ServiceRequest/sr1"), null, null));

        assertEquals("ServiceRequest/sr1", json.at("/dispatchedOrders/0").asText());
        assertFalse(json.has("performer"), "null performer should be omitted");
        assertFalse(json.has("fulfillmentTasks"), "null fulfillmentTasks should be omitted");
    }

    /** CRD 2.2.1 prefetch keys; CDS Hooks 2.0: a null prefetch value means the template has no data. */
    @Test
    void prefetchBuilderWritesEncounterAndCoverageKeys() throws Exception {
        JsonNode encounter = mapper.readTree("{\"resourceType\":\"Encounter\",\"id\":\"e1\"}");
        JsonNode coverage = mapper.readTree("{\"resourceType\":\"Bundle\",\"type\":\"searchset\"}");

        JsonNode prefetch = mapper.valueToTree(CrdPrefetch.builder().encounter(encounter).coverage(coverage).build());

        assertEquals(encounter, prefetch.get(CrdPrefetch.ENCOUNTER));
        assertEquals(coverage, prefetch.get(CrdPrefetch.COVERAGE));
        assertEquals("encounter", CrdPrefetch.ENCOUNTER);
        assertEquals("coverage", CrdPrefetch.COVERAGE);

        assertEquals("{\"encounter\":null}", mapper.writeValueAsString(CrdPrefetch.builder().encounter(null).build()));
    }

    @Test
    void nullPrefetchValueSerializesAsNullNotOmitted() throws Exception {
        CdsHookRequest request = CdsHookRequest.of(
                new CrdHookContext.OrderSign("Practitioner/doc1", "p1", null, mapper.readTree("{\"resourceType\":\"Bundle\"}")),
                CrdPrefetch.builder().putNoData("coverage").put("patient", null).build());

        JsonNode prefetch = mapper.readTree(mapper.writeValueAsString(request)).get("prefetch");

        assertTrue(prefetch.has("coverage") && prefetch.get("coverage").isNull());
        assertTrue(prefetch.has("patient") && prefetch.get("patient").isNull());
        assertEquals(List.of("coverage", "patient"), List.copyOf(request.prefetch().keySet()));
    }

    @Test
    void rawMapWithNullValueIsAcceptedButNullKeyIsStillRejected() throws Exception {
        java.util.Map<String, Object> prefetch = new java.util.HashMap<>();
        prefetch.put("coverage", null);
        CdsHookRequest request = new CdsHookRequest("order-sign", "i", java.util.Map.of("patientId", "p"), prefetch);
        assertEquals("{\"coverage\":null}", mapper.writeValueAsString(request.prefetch()));

        java.util.Map<String, Object> nullKey = new java.util.HashMap<>();
        nullKey.put(null, "x");
        assertThrows(NullPointerException.class,
                () -> new CdsHookRequest("order-sign", "i", java.util.Map.of("patientId", "p"), nullKey));
        assertThrows(NullPointerException.class, () -> CrdPrefetch.builder().put(null, null));
    }
}
