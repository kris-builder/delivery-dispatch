package org.example.delivery.fulfillment;

import java.net.URI;
import java.util.stream.IntStream;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Synthetic upstream. No receipt, authorization, delivery result or fee is seeded here. */
@RestController
@Profile("demo-showcase & identity-demo & recipient-demo & !prod")
class LiveBatchController {
    private final InboundBatches batches;
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    LiveBatchController(InboundBatches batches, JdbcClient jdbc, ObjectMapper json) {
        this.batches = batches;
        this.jdbc = jdbc;
        this.json = json;
    }

    record Request(JsonNode requestId) {}

    @PostMapping("/api/v1/staff/inbound-batches/live")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ResponseEntity<InboundBatches.BatchDetail> create(@AuthenticationPrincipal EmployeePrincipal actor,
                                                             @RequestBody Request request) {
        InboundBatches.requireNetworkStaff(actor, true);
        String id = InboundBatches.requiredText(request.requestId(), 12, "预报编号");
        if (!id.matches("[0-9]{12}")) throw InboundBatches.invalid("预报编号应为 12 位数字。");
        String source = "LIVE-" + id;
        var lines = IntStream.rangeClosed(1, 3).mapToObj(i -> {
            String street = i == 3 ? "云澜支路" : "演示东路";
            String community = i == 3 ? "云澜东苑二期" : "江岸示范小区";
            return new InboundBatches.ManifestLine(text("00" + id + i),
                    text(i == 2 ? "+8610000000102" : "+8610000000101"), text(street), text(community),
                    text(street + " " + community + " " + i + "号楼"), null, null,
                    text(i == 2 ? "李女士" : "张先生"));
        }).toList();
        var result = batches.importManifest(actor, new InboundBatches.Manifest(text("JIANGAN-DEMO"), text(source), lines));
        if (!result.created()) return ResponseEntity.ok(result.batch());
        // Never attach a synthetic agreement to a pre-existing waybill from another manifest.
        int inserted = jdbc.sql("""
                INSERT INTO delivery_agreement(parcel_id, method, home_address, confirmation_source,
                                               confirmed_at, consent_reference)
                SELECT p.id, 'HOME', e.address, 'SYNTHETIC', :now, :source
                FROM inbound_expected e JOIN parcel p ON p.id=e.parcel_id
                WHERE e.batch_id=:batch AND p.network_id=:unit AND p.stage='EXPECTED'
                  AND NOT EXISTS (SELECT 1 FROM inbound_expected old WHERE old.parcel_id=p.id AND old.batch_id<>e.batch_id)
                  AND NOT EXISTS (SELECT 1 FROM delivery_agreement a WHERE a.parcel_id=p.id)
                """).param("now", BeijingTime.now()).param("source", source).param("unit", actor.unitId())
                .param("batch", result.batch().id()).update();
        if (inserted != lines.size()) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "LIVE_MANIFEST_CONFLICT", "演示运单已存在，请重新生成批次。");
        }
        return ResponseEntity.created(URI.create("/api/v1/staff/inbound-batches/" + result.batch().id())).body(result.batch());
    }

    private JsonNode text(String value) {
        return json.valueToTree(value);
    }
}
