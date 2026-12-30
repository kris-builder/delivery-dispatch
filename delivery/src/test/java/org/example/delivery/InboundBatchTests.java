package org.example.delivery;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

import static org.example.delivery.AuthHttpClient.expect;
import static org.example.delivery.EmployeeSessionTests.TEMP;
import static org.example.delivery.EmployeeSessionTests.UPDATED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("identity-demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"delivery.demo.temporary-password=Demo-Temporary-001", "spring.application.name=delivery-inbound-batch-tests"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InboundBatchTests {
    static final String BATCHES = "/staff/inbound-batches";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;

    @BeforeAll
    void activateAccounts() throws Exception {
        for (String name : List.of("dispatcher-zhou", "dispatcher-other", "operator-xu", "station-leader-a")) {
            activate(port, name);
        }
    }

    @Test
    void importsOnlyExpectedPiecesAndReplaysTheSameManifest() throws Exception {
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu")) {
            var first = Map.of("waybillNo", "000726050018", "street", "后湖大道", "community", "百步亭花园",
                    "recipientPhone", "+8610000000101");
            var second = Map.of("waybillNo", "000726050021");
            var manifest = manifest("BATCH-IMPORT", List.of(first, second));
            var batch = expect(201, dispatcher.post(BATCHES, manifest, dispatcher.csrf()));
            String id = batch.path("id").asText();
            assertEquals(2, batch.path("expectedCount").asInt());
            assertEquals(0, batch.path("receivedCount").asInt());
            assertEquals("000726050018", batch.path("expected").get(0).path("waybillNo").asText());
            assertEquals("后湖大道", batch.path("expected").get(0).path("street").asText());
            assertEquals(batch, expect(200, operator.get(BATCHES + "/" + id)));
            assertTrue(expect(200, operator.get(BATCHES)).findValues("id").stream()
                    .anyMatch(value -> id.equals(value.asText())));
            assertEquals(batch, expect(200, dispatcher.post(BATCHES,
                    manifest("BATCH-IMPORT", List.of(second, first)), dispatcher.csrf())));
            assertEquals("INBOUND_MANIFEST_CONFLICT", expect(409, dispatcher.post(BATCHES,
                    manifest("BATCH-IMPORT", List.of(first)), dispatcher.csrf())).path("code").asText());
            assertEquals(2, jdbc.sql("SELECT COUNT(*) FROM inbound_expected WHERE batch_id = :id")
                    .param("id", id).query(Integer.class).single());
            assertEquals("+8610000000101", jdbc.sql("SELECT recipient_phone FROM parcel WHERE waybill_no = '000726050018'")
                    .query(String.class).single());
            assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM parcel WHERE waybill_no IN ('000726050018', '000726050021') AND holder_unit_id IS NOT NULL")
                    .query(Integer.class).single());
        }
    }

    @Test
    void checksSessionRoleCsrfNetworkAndRejectsNumericWaybills() throws Exception {
        try (var dispatcher = login(port, "dispatcher-zhou"); var external = login(port, "dispatcher-other");
             var operator = login(port, "operator-xu"); var leader = login(port, "station-leader-a")) {
            var manifest = manifest("BATCH-SCOPE", List.of(Map.of("waybillNo", "0007")));
            expect(403, dispatcher.post(BATCHES, manifest, null));
            expect(403, external.post(BATCHES, manifest, external.csrf()));
            expect(403, operator.post(BATCHES, manifest, operator.csrf()));
            expect(403, leader.get(BATCHES));
            expect(400, dispatcher.post(BATCHES, manifest("BATCH-SCOPE", List.of(Map.of("waybillNo", 7))), dispatcher.csrf()));
            assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM inbound_batch WHERE source_batch_no = 'BATCH-SCOPE'")
                    .query(Integer.class).single());
            var batch = expect(201, dispatcher.post(BATCHES, manifest, dispatcher.csrf()));
            expect(404, external.get(BATCHES + "/" + batch.path("id").asText()));
            assertEquals(0, expect(200, external.get(BATCHES)).size());
        }
    }

    @Test
    void twoExpectedBatchesReferenceOneParcelAndKeepTheirOwnSourceAddresses() throws Exception {
        try (var dispatcher = login(port, "dispatcher-zhou")) {
            var first = expect(201, dispatcher.post(BATCHES, manifest("BATCH-X",
                    List.of(Map.of("waybillNo", "0008", "street", "后湖大道"))), dispatcher.csrf()));
            var other = expect(201, dispatcher.post(BATCHES, manifest("BATCH-Y",
                    List.of(Map.of("waybillNo", "0008", "street", "安居路"))), dispatcher.csrf()));
            assertEquals("后湖大道", first.path("expected").get(0).path("street").asText());
            assertEquals("安居路", other.path("expected").get(0).path("street").asText());
            assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM parcel WHERE waybill_no = '0008'").query(Integer.class).single());
            assertEquals(2, jdbc.sql("""
                    SELECT COUNT(*) FROM inbound_expected e JOIN parcel p ON p.id = e.parcel_id WHERE p.waybill_no = '0008'
                    """).query(Integer.class).single());
        }
    }

    @Test
    void importsAndReceivesBrandedParcelsWithoutChangingExactWaybills() throws Exception {
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu")) {
            var sf = Map.of("waybillNo", "SF0123456789012", "brandCode", "SF",
                    "brandPayload", Map.of("routing", Map.of("threeSegmentCode", "01-HB-A9")));
            var zto = Map.of("waybillNo", "00ZTO-a", "brandCode", "ZTO",
                    "brandPayload", Map.of("routingSegments", List.of("09", "WH", "a2")));
            var legacy = Map.of("waybillNo", "000LEGACY");
            var request = manifest("S4-BRAND", List.of(sf, Map.of("waybillNo", "00ZTO-a"), legacy));
            var batch = expect(201, dispatcher.post(BATCHES, request, dispatcher.csrf()));
            assertParcel("SF0123456789012", "EXPECTED|SF|-");
            assertParcel("00ZTO-a", "EXPECTED|-|-");
            assertEquals("INVALID_REQUEST", expect(400, dispatcher.post(BATCHES,
                    manifest("S4-UNKNOWN", List.of(Map.of("waybillNo", "000UNKNOWN", "brandCode", "UNKNOWN"))),
                    dispatcher.csrf())).path("code").asText());
            var changed = manifest("S4-BRAND", List.of(Map.of("waybillNo", "SF0123456789012", "brandCode", "SF"),
                    Map.of("waybillNo", "00ZTO-a"), legacy));
            assertEquals(batch, expect(200, dispatcher.post(BATCHES, changed, dispatcher.csrf())));

            String scans = BATCHES + "/" + batch.path("id").asText() + "/receipts";
            var csrf = operator.csrf();
            assertEquals("WAYBILL_NOT_EXPECTED", expect(409, operator.post(scans,
                    Map.of("waybillNo", "sf0123456789012"), csrf, "s4-brand-wrong-case")).path("code").asText());
            assertEquals("WAYBILL_BRAND_CONFLICT", expect(409, operator.post(scans,
                    Map.of("waybillNo", "SF0123456789012", "brandCode", "ZTO"),
                    csrf, "s4-brand-sf")).path("code").asText());
            assertParcel("SF0123456789012", "EXPECTED|SF|-");
            var sfScan = Map.of("waybillNo", "SF0123456789012");
            var sfReceipt = expect(201, operator.post(scans, sfScan, csrf, "s4-brand-sf"));
            assertEquals(sfReceipt, expect(201, operator.post(scans, sfScan, csrf, "s4-brand-sf")));
            var receipt = expect(201, operator.post(scans, zto, csrf, "s4-brand-zto"));
            assertEquals(receipt, expect(201, operator.post(scans, zto, csrf, "s4-brand-zto")));
            assertEquals(receipt, expect(201, operator.post(scans,
                    Map.of("waybillNo", "00ZTO-a", "brandCode", "ZTO"), csrf, "s4-brand-zto")));
            assertEquals("IDEMPOTENCY_KEY_REUSED", expect(409, operator.post(scans,
                    Map.of("waybillNo", "00ZTO-a", "brandCode", "SF"), csrf, "s4-brand-zto")).path("code").asText());
            assertEquals("WAYBILL_BRAND_CONFLICT", expect(409, operator.post(scans,
                    Map.of("waybillNo", "00ZTO-a", "brandCode", "SF"), csrf, "s4-brand-conflict")).path("code").asText());
            expect(201, operator.post(scans, legacy, csrf, "s4-brand-legacy"));
            assertParcel("SF0123456789012", "IN_STATION|SF|-");
            assertParcel("00ZTO-a", "IN_STATION|ZTO|-");
            assertParcel("000LEGACY", "IN_STATION|-|-");
        }
    }

    @Test
    void retainsStoredBrandAndIgnoresRetiredPayloadOnlyScan() throws Exception {
        String waybill = "SF1111111111111";
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu")) {
            var batch = expect(201, dispatcher.post(BATCHES, manifest("SCAN-STORED-BRAND", List.of(
                    Map.of("waybillNo", waybill, "brandCode", "ZTO"))), dispatcher.csrf()));
            String scans = BATCHES + "/" + batch.path("id").asText() + "/receipts";
            var csrf = operator.csrf();
            assertEquals("WAYBILL_NOT_EXPECTED", expect(409, operator.post(scans,
                    Map.of("waybillNo", "SF9999999999999", "brandCode", "UNKNOWN"),
                    csrf, "scan-missing-before-brand-parse")).path("code").asText());
            var payloadOnlyScan = Map.of("waybillNo", waybill,
                    "brandPayload", Map.of("routingSegments", List.of("09", "HB", "b2")));
            expect(201, operator.post(scans, payloadOnlyScan, csrf, "scan-stored-payload"));
            assertParcel(waybill, "IN_STATION|ZTO|-");
            assertEquals("ALREADY_RECEIVED", expect(200, operator.post(scans, Map.of("waybillNo", waybill),
                    csrf, "scan-stored-waybill-only")).path("status").asText());
            assertParcel(waybill, "IN_STATION|ZTO|-");
        }
    }

    @Test
    void infersManifestBrandWhenUnspecified() throws Exception {
        String waybill = "SF2222222222222";
        try (var dispatcher = login(port, "dispatcher-zhou")) {
            var line = Map.of("waybillNo", waybill,
                    "brandPayload", Map.of("routing", Map.of("threeSegmentCode", "02-HB-C8")));
            expect(201, dispatcher.post(BATCHES, manifest("MANIFEST-INFERRED-BRAND", List.of(line)), dispatcher.csrf()));
            assertParcel(waybill, "EXPECTED|SF|-");
        }
    }

    @Test
    void infersBrandForNewUnlistedParcelWithoutCountingItAsReceived() throws Exception {
        String waybill = "ZTO01234567890456";
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu")) {
            var batch = expect(201, dispatcher.post(BATCHES, manifest("UNLISTED-INFERRED-BRAND",
                    List.of(Map.of("waybillNo", "000UNLISTED-EXPECTED"))), dispatcher.csrf()));
            String path = BATCHES + "/" + batch.path("id").asText();
            expect(200, operator.post(path + "/quarantines",
                    Map.of("kind", "UNLISTED", "waybillNo", waybill, "physicalConfirmed", true),
                    operator.csrf(), "unlisted-inferred-brand"));
            assertParcel(waybill, "QUARANTINED|ZTO|-");
            assertEquals(0, expect(200, operator.get(path)).path("receivedCount").asInt());
        }
    }

    @Test
    void preservesTheLegacyManifestFingerprint() throws Exception {
        try (var dispatcher = login(port, "dispatcher-zhou")) {
            var request = manifest("S4-LEGACY-HASH", List.of(Map.of("waybillNo", "SF3333333333333")));
            var batch = expect(201, dispatcher.post(BATCHES, request, dispatcher.csrf()));
            String oldPayload = """
                    [{"waybillNo":"SF3333333333333","recipientPhone":null,"street":null,"community":null,"address":null}]
                    """.strip();
            assertEquals(1, jdbc.sql("""
                    SELECT COUNT(*) FROM inbound_batch WHERE id = :batch
                      AND source_fingerprint = UNHEX(SHA2(:legacy, 256))
                    """).param("batch", batch.path("id").asText()).param("legacy", oldPayload).query(Integer.class).single());
            assertParcel("SF3333333333333", "EXPECTED|SF|-");
        }
    }

    @Test
    void replaysHistoricalGridFingerprintsWithoutChangingCustodyOrAcceptingChangedRequests() throws Exception {
        String waybill = "SF4444444444444";
        var oldRouting = Map.of("routing", Map.of("threeSegmentCode", "01-HB-09"));
        var changedRouting = Map.of("routing", Map.of("threeSegmentCode", "01-HB-10"));
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu")) {
            var line = Map.of("waybillNo", waybill, "brandCode", "SF", "brandPayload", oldRouting);
            var request = manifest("S4-RETIRED-HASH", List.of(line));
            var batch = expect(201, dispatcher.post(BATCHES, request, dispatcher.csrf()));
            String batchId = batch.path("id").asText();
            String oldSource = """
                    [{"waybillNo":"SF4444444444444","recipientPhone":null,"street":null,"community":null,"address":null,"brandCode":"SF","gridCode":"01-HB-09"}]
                    """.strip();
            jdbc.sql("UPDATE inbound_batch SET source_fingerprint = UNHEX(SHA2(:old, 256)) WHERE id = :id")
                    .param("old", oldSource).param("id", batchId).update();
            var padded = Map.of("waybillNo", " " + waybill + " ", "brandCode", "SF", "brandPayload", oldRouting);
            assertEquals("INVALID_REQUEST", expect(400, dispatcher.post(BATCHES,
                    manifest("S4-RETIRED-HASH", List.of(padded)), dispatcher.csrf())).path("code").asText());
            // The historic API rejected surrounding whitespace rather than normalizing the waybill.
            var replay = expect(200, dispatcher.post(BATCHES, request, dispatcher.csrf()));
            assertEquals(batchId, replay.path("id").asText());
            assertEquals(batch, replay);
            var changed = Map.of("waybillNo", waybill, "brandCode", "SF", "brandPayload", changedRouting);
            assertEquals("INBOUND_MANIFEST_CONFLICT", expect(409, dispatcher.post(BATCHES,
                    manifest("S4-RETIRED-HASH", List.of(changed)), dispatcher.csrf())).path("code").asText());
            String scans = BATCHES + "/" + batchId + "/receipts";
            String key = "s4-retired-scan-hash";
            var csrf = operator.csrf();
            var receipt = expect(201, operator.post(scans, line, csrf, key));
            String oldScan = """
                    {"batchId":%s,"waybill":{"waybillNo":"SF4444444444444","brandCode":"SF","gridCode":"01-HB-09"}}
                    """.formatted(batchId).strip();
            assertEquals(1, jdbc.sql("""
                    UPDATE operation_receipt SET request_hash = UNHEX(SHA2(:old, 256))
                    WHERE command = 'INBOUND_RECEIPT' AND operation_key = :key
                    """).param("old", oldScan).param("key", key).update());
            assertEquals(receipt, expect(201, operator.post(scans, line, csrf, key)));
            assertEquals("IDEMPOTENCY_KEY_REUSED", expect(409, operator.post(scans, changed, csrf, key)).path("code").asText());
            assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM inbound_receipt WHERE batch_id = :id")
                    .param("id", batchId).query(Integer.class).single());
            assertParcel(waybill, "IN_STATION|SF|-");
        }
    }

    @Test
    void rejectsReceiptFromTerminalStateWithoutCreatingAnActiveReceipt() throws Exception {
        try (var dispatcher = login(port, "dispatcher-zhou"); var operator = login(port, "operator-xu")) {
            var line = Map.of("waybillNo", "000S4-DELIVERED");
            var batch = expect(201, dispatcher.post(BATCHES, manifest("S4-FSM", List.of(line)), dispatcher.csrf()));
            jdbc.sql("UPDATE parcel SET stage = 'DELIVERED' WHERE waybill_no = '000S4-DELIVERED'").update();
            String scans = BATCHES + "/" + batch.path("id").asText() + "/receipts";
            assertEquals("PARCEL_STATE_CONFLICT", expect(409, operator.post(scans, line, operator.csrf(),
                    "s4-fsm-terminal")).path("code").asText());
            assertParcel("000S4-DELIVERED", "DELIVERED|-|-");
            assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM inbound_receipt WHERE batch_id = :batch")
                    .param("batch", batch.path("id").asText()).query(Integer.class).single());
        }
    }

    private void assertParcel(String waybill, String state) {
        assertEquals(state, jdbc.sql("""
                SELECT CONCAT(stage, '|', COALESCE(brand_code, '-'), '|', COALESCE(grid_code, '-'))
                FROM parcel WHERE waybill_no = :waybill
                """).param("waybill", waybill).query(String.class).single());
    }

    static Map<String, ?> manifest(String code, List<? extends Map<String, ?>> parcels) {
        return Map.of("targetNetworkCode", "JIANGAN-DEMO", "sourceBatchNo", code, "parcels", parcels);
    }

    /** 合成 HOME 约定夹具：为已预报包裹登记上门约定，供领取/分配/回库测试复用。 */
    static void confirmHome(JdbcClient jdbc, String waybill) {
        jdbc.sql("""
                INSERT INTO delivery_agreement
                    (parcel_id, method, home_address, confirmation_source, confirmed_at)
                SELECT id, 'HOME', '合成上门地址', 'SYNTHETIC', '2026-11-25 08:0:00'
                FROM parcel WHERE waybill_no = :waybill
                """).param("waybill", waybill).update();
    }

    static void activate(int port, String name) throws Exception {
        try (var client = new AuthHttpClient(port)) {
            expect(200, client.login(name, TEMP));
            expect(200, client.post("/employee-auth/password-changes",
                    Map.of("temporaryPassword", TEMP, "newPassword", UPDATED), client.csrf()));
        }
    }

    static AuthHttpClient login(int port, String name) throws Exception {
        var client = new AuthHttpClient(port);
        try {
            expect(200, client.login(name, UPDATED));
            return client;
        } catch (Exception | AssertionError failure) {
            client.close();
            throw failure;
        }
    }
}
