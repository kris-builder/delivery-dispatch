package org.example.delivery.station;

import java.net.URI;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.station.AreaGridRules.Rule;
import org.example.delivery.station.StationQueries.Page;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(AreaGridRuleController.PATH)
class AreaGridRuleController {
    static final String PATH = "/api/v1/staff/area-grid-rules";
    private final AreaGridRules rules;

    AreaGridRuleController(AreaGridRules rules) {
        this.rules = rules;
    }

    @GetMapping
    Page<Rule> list(@AuthenticationPrincipal EmployeePrincipal employee,
                    @RequestParam(defaultValue = "1") int page,
                    @RequestParam(defaultValue = "20") int pageSize) {
        StationQueryController.requireValidPage(page, pageSize);
        return rules.list(AreaRuleController.context(employee), page, pageSize);
    }

    @GetMapping("/{id}")
    Rule get(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long id) {
        return rules.get(AreaRuleController.context(employee), id);
    }

    @PostMapping
    ResponseEntity<Rule> create(@AuthenticationPrincipal EmployeePrincipal employee, @RequestBody CreateRule input) {
        Rule rule = rules.create(AreaRuleController.context(employee), employee.accountId(), input.brandCode(),
                input.gridCode(), AreaRuleController.areaId(input.areaId()));
        return ResponseEntity.created(URI.create(PATH + "/" + rule.id())).body(rule);
    }

    @PatchMapping("/{id}")
    Rule change(@AuthenticationPrincipal EmployeePrincipal employee, @PathVariable long id, @RequestBody ChangeRule input) {
        if (input.active() == null) {
            throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请选择规则的启用状态。");
        }
        Long area = input.areaId() == null ? null : AreaRuleController.areaId(input.areaId());
        return rules.change(AreaRuleController.context(employee), employee.accountId(), id, area, input.active());
    }

    record CreateRule(String brandCode, String gridCode, String areaId) {}
    record ChangeRule(String areaId, Boolean active) {}
}
