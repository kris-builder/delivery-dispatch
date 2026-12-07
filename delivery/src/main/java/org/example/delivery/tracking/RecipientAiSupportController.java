package org.example.delivery.tracking;

import java.io.IOException;
import java.util.concurrent.Executor;

import jakarta.servlet.http.HttpServletRequest;
import org.example.delivery.governance.TraceContext;
import org.example.delivery.identity.RecipientPrincipal;
import org.example.delivery.web.ApiProblems;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.JsonNode;

@RestController
class RecipientAiSupportController {
    private final AiSupportFacadeService facade;
    private final AiSupportGateway gateway;
    private final AiSupportProperties properties;
    private final Executor emitterExecutor;

    RecipientAiSupportController(AiSupportFacadeService facade, AiSupportGateway gateway, AiSupportProperties properties,
                                 @Qualifier("applicationTaskExecutor") Executor emitterExecutor) {
        this.facade = facade;
        this.gateway = gateway;
        this.properties = properties;
        this.emitterExecutor = emitterExecutor;
    }

    @PostMapping("/api/v1/me/parcels/{parcelId}/support-messages")
    ResponseEntity<?> query(@PathVariable long parcelId, @AuthenticationPrincipal RecipientPrincipal recipient,
                            @RequestBody Question input) {
        var snapshot = facade.read(recipient.normalizedPhone(), parcelId);
        if (snapshot.isEmpty()) {
            return AiSupportInternalFacadeController.missingParcel();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                gateway.query(parcelId, recipient.normalizedPhone(), validate(input), snapshot.orElseThrow()).join());
    }

    @PostMapping("/api/v1/me/parcels/{parcelId}/support-messages/stream")
    ResponseEntity<?> stream(@PathVariable long parcelId, @AuthenticationPrincipal RecipientPrincipal recipient,
                             @RequestBody Question input, HttpServletRequest request) throws IOException {
        var snapshot = facade.read(recipient.normalizedPhone(), parcelId);
        if (snapshot.isEmpty()) {
            return AiSupportInternalFacadeController.missingParcel();
        }
        String question = validate(input);
        var emitter = new SseEmitter(properties.timeoutMs() + 5_000);
        emitter.send(SseEmitter.event().name("meta").data(new StreamMeta(Long.toString(parcelId), TraceContext.current())));
        request.setAttribute("recipientAiSupportStreamAdmitted", Boolean.TRUE);
        gateway.query(parcelId, recipient.normalizedPhone(), question, snapshot.orElseThrow())
                .whenCompleteAsync((reply, failure) -> {
                    if (failure != null) {
                        emitter.completeWithError(failure);
                        return;
                    }
                    try {
                        emitter.send(SseEmitter.event().name("delta").data(new StreamDelta(reply.answer())));
                        emitter.send(SseEmitter.event().name("done").data(reply));
                        emitter.complete();
                    } catch (IOException | IllegalStateException disconnected) {
                        emitter.completeWithError(disconnected);
                    }
                }, emitterExecutor);
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).cacheControl(CacheControl.noStore()).body(emitter);
    }

    private static String validate(Question input) {
        String question = input.question() != null && input.question().isTextual() ? input.question().asText() : null;
        if (question == null || question.isBlank() || question.codePointCount(0, question.length()) > 500) {
            throw new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请输入不超过 500 字的问题。");
        }
        return question.strip();
    }

    record Question(JsonNode question) {}
    record StreamMeta(String parcelId, String traceId) {}
    record StreamDelta(String text) {}
}
