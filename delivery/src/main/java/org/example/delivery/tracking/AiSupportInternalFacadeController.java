package org.example.delivery.tracking;

import org.example.delivery.web.ApiProblems;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AiSupportInternalFacadeController {
    private final ParcelScopeTokenService tokens;
    private final AiSupportFacadeService facade;

    AiSupportInternalFacadeController(ParcelScopeTokenService tokens, AiSupportFacadeService facade) {
        this.tokens = tokens;
        this.facade = facade;
    }

    @GetMapping("/api/v1/internal/ai-support/parcels/{parcelId}/{tool:facts|timeline|eta|pickup}")
    ResponseEntity<?> read(@PathVariable String parcelId, @PathVariable String tool,
                           @RequestHeader(name = ParcelScopeTokenService.INTERNAL_HEADER, required = false) String internalToken,
                           @RequestHeader(name = ParcelScopeTokenService.SCOPE_HEADER, required = false) String scopeToken) {
        if (!tokens.acceptsInternalToken(internalToken)) {
            throw new ApiProblems.Failure(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "内部服务令牌无效。");
        }
        final long id;
        try {
            id = Long.parseLong(parcelId);
        } catch (NumberFormatException invalid) {
            return missingParcel();
        }
        return tokens.verify(scopeToken, id).flatMap(scope -> facade.read(scope, id))
                .<ResponseEntity<?>>map(snapshot -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                        .body(switch (tool) {
                            case "facts" -> snapshot.facts();
                            case "timeline" -> snapshot.timeline();
                            case "eta" -> snapshot.eta();
                            case "pickup" -> snapshot.pickup();
                            default -> throw new IllegalStateException("Unexpected read-only tool");
                        })).orElseGet(AiSupportInternalFacadeController::missingParcel);
    }

    static ResponseEntity<MissingParcel> missingParcel() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .cacheControl(CacheControl.noStore())
                .body(new MissingParcel("about:blank", "Not Found", 404, "未找到运单。", "RESOURCE_NOT_FOUND"));
    }

    record MissingParcel(String type, String title, int status, String detail, String code) {}
}
