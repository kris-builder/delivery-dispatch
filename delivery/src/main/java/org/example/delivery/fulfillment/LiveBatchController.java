package org.example.delivery.fulfillment;

import java.net.URI;
import java.util.stream.IntStream;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.time.BeijingTime;
import org.example.delivery.web.ApiProblems;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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
@Profile("demo-showcase & identity-demo & !prod")
class LiveBatchController {
    private final InboundBatches batches;
    private final ManifestHomeTasks homeTasks;
    private final ObjectMapper json;

    LiveBatchController(InboundBatches batches, ManifestHomeTasks homeTasks, ObjectMapper json) {
        this.batches = batches;
        this.homeTasks = homeTasks;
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
        long batch = Long.parseLong(result.batch().id());
        int inserted = homeTasks.recordSyntheticDefaults(actor, batch, BeijingTime.now());
        if (inserted != lines.size()) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "LIVE_MANIFEST_CONFLICT", "演示运单已存在，请重新生成批次。");
        }
        return ResponseEntity.created(URI.create("/api/v1/staff/inbound-batches/" + result.batch().id())).body(result.batch());
    }

    private JsonNode text(String value) {
        return json.valueToTree(value);
    }
}
