package io.github.dflippojr.fhircrdrouter.examples;

import io.github.dflippojr.fhircrdrouter.client.CdsHookRequest;
import io.github.dflippojr.fhircrdrouter.client.CdsHookResponse;
import io.github.dflippojr.fhircrdrouter.client.CdsHooksClient;
import io.github.dflippojr.fhircrdrouter.client.CdsServiceDescriptor;
import io.github.dflippojr.fhircrdrouter.client.ConnectionVerification;
import io.github.dflippojr.fhircrdrouter.client.crd.CoverageInformation;
import io.github.dflippojr.fhircrdrouter.client.crd.CrdHookContext;
import io.github.dflippojr.fhircrdrouter.client.crd.CrdPrefetch;
import io.github.dflippojr.fhircrdrouter.core.ConnectionRecord;
import io.github.dflippojr.fhircrdrouter.core.ConnectionStore;
import io.github.dflippojr.fhircrdrouter.core.FileBasedConnectionStore;
import io.github.dflippojr.fhircrdrouter.core.PayerRouter;
import io.github.dflippojr.fhircrdrouter.credential.local.EncryptedLocalCredentialProvider;
import io.github.dflippojr.fhircrdrouter.testpayer.PretendPayer;
import io.github.dflippojr.fhircrdrouter.testpayer.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;

/**
 * End-to-end demo: start a {@link PretendPayer}, load a sample connection
 * record, resolve it through {@link PayerRouter}, verify the connection and
 * record {@code lastVerifiedAt}, then make a real CDS Hooks discovery + hook
 * call against the pretend payer via {@link CdsHooksClient}.
 *
 * <p>Run with {@code ./mvnw install -DskipTests -DskipITs} then
 * {@code ./mvnw -pl examples-quickstart exec:java} from the repo root.
 */
public final class QuickstartMain {

    public static void main(String[] args) throws IOException {
        try (PretendPayer payer = PretendPayer.start()) {
            // A CRD 2.x-style answer: an instructions card plus a coverage-information system action.
            payer.changeServices(new Service("prior-auth-check", "order-sign", "Checks prior auth requirements",
                    Map.of("patient", "Patient/{{context.patientId}}",
                            "coverage", "Coverage?patient={{context.patientId}}&status=active")))
                    .answer("prior-auth-check", resource("/mock-payer/prior-auth-check.json"));
            System.out.println("Pretend payer listening on " + payer.baseUrl());

            Path workDir = createOwnerOnlyTempDirectory("fhir-crd-router-quickstart");
            ConnectionStore store = new FileBasedConnectionStore(workDir.resolve("connections.yaml"));
            seedFromSampleYaml(store, payer.baseUrl());

            PayerRouter router = new PayerRouter(store);
            ConnectionRecord record = router.resolve("DEMO-PAYER", io.github.dflippojr.fhircrdrouter.core.Environment.SANDBOX);
            System.out.println("Resolved connection: " + record);

            EncryptedLocalCredentialProvider credentials =
                    new EncryptedLocalCredentialProvider(workDir.resolve("credentials"));
            CdsHooksClient client = CdsHooksClient.builder(credentials)
                    .exchangeListener(io.github.dflippojr.fhircrdrouter.client.PayerExchangeListener.metadataOnly(
                            m -> System.out.printf("%s payer=%s env=%s %s attempt=%d start=%s status=%s %d ms %s%n",
                                    m.phase(), m.payerId(), m.environment(), m.method(), m.attempt(), m.startedAt(),
                                    m.statusCode().isPresent() ? m.statusCode().getAsInt() : "none",
                                    m.elapsed().toMillis(), m.outcome())))
                    .build();

            ConnectionVerification report = client.verify(record);
            System.out.println("Verification: " + report);
            if (report.ok()) {
                store.save(record.withLastVerifiedAt(report.checkedAt()));
                record = router.resolve("DEMO-PAYER", io.github.dflippojr.fhircrdrouter.core.Environment.SANDBOX);
                System.out.println("Recorded lastVerifiedAt=" + record.lastVerifiedAt());
            }

            List<CdsServiceDescriptor> services = client.discoverServices(record);
            System.out.println("Discovered services: " + services);

            // A draft order being signed, with the patient and coverage the payer asked to have prefetched.
            ObjectMapper json = new ObjectMapper();
            JsonNode draftOrders = json.readTree("""
                    {"resourceType":"Bundle","type":"collection","entry":[{"resource":{
                      "resourceType":"ServiceRequest","id":"sr-1","status":"draft","intent":"order",
                      "code":{"coding":[{"system":"http://www.ama-assn.org/go/cpt","code":"72148"}]},
                      "subject":{"reference":"Patient/pat-1"},"insurance":[{"reference":"Coverage/cov-1"}]}}]}""");
            CdsHookRequest request = CdsHookRequest.of(
                    new CrdHookContext.OrderSign("Practitioner/prac-1", "pat-1", null, draftOrders),
                    CrdPrefetch.builder()
                            .patient(json.readTree("{\"resourceType\":\"Patient\",\"id\":\"pat-1\"}"))
                            .coverage(json.readTree("""
                                    {"resourceType":"Bundle","type":"searchset","entry":[{"resource":
                                      {"resourceType":"Coverage","id":"cov-1","status":"active"}}]}"""))
                            .build());

            CdsHookResponse response = client.callHook(record, "prior-auth-check", request);
            System.out.println("Hook response cards: " + response.cards());
            for (CoverageInformation info : response.coverageInformation()) {
                System.out.println("Coverage information for " + info.resourceReference()
                        + ": covered=" + info.covered() + ", pa-needed=" + info.paNeeded()
                        + ", assertion=" + info.coverageAssertionId());
            }
        }
    }

    /**
     * Creates the demo's work directory readable only by the current user,
     * since it holds the encrypted credential store and its key: {@code rwx------}
     * on POSIX filesystems, and an ACL granting access to the current user
     * alone elsewhere (Windows/NTFS).
     */
    private static Path createOwnerOnlyTempDirectory(String prefix) throws IOException {
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            return Files.createTempDirectory(prefix,
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        }
        UserPrincipal owner = FileSystems.getDefault().getUserPrincipalLookupService()
                .lookupPrincipalByName(System.getProperty("user.name"));
        AclEntry ownerFullControl = AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(owner)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                .setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT)
                .build();
        FileAttribute<List<AclEntry>> ownerOnlyAcl = new FileAttribute<>() {
            @Override
            public String name() {
                return "acl:acl";
            }

            @Override
            public List<AclEntry> value() {
                return List.of(ownerFullControl);
            }
        };
        return Files.createTempDirectory(prefix, ownerOnlyAcl);
    }

    /**
     * Reads {@code sample-connections.yaml} from the classpath and writes each
     * record into the given store via the normal {@link ConnectionRecord}
     * builder — done by hand here (rather than bulk-loading the YAML straight
     * into the store) just to keep this example's only Jackson-YAML-specific
     * code inside {@code FileBasedConnectionStore} itself. {@code ${pretendPayer}} in the file stands
     * for {@code payerUrl}, since the pretend payer takes a free port.
     */
    private static void seedFromSampleYaml(ConnectionStore store, String payerUrl) throws IOException {
        String yaml = resource("/sample-connections.yaml").replace("${pretendPayer}", payerUrl);
        ObjectMapper yamlMapper = new ObjectMapper(new com.fasterxml.jackson.dataformat.yaml.YAMLFactory());
        for (ConnectionRecord record : yamlMapper.readValue(yaml, ConnectionRecord[].class)) {
            store.save(record);
        }
    }

    private static String resource(String name) throws IOException {
        try (InputStream in = QuickstartMain.class.getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException(name + " not found on classpath");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
