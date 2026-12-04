package org.example.delivery.fulfillment;

import org.example.delivery.operation.OperationReceipts;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

@RestController
class EcommerceWebhookController {
    private final ExternalIntercepts intercepts;
    private final ObjectReader reader;

    EcommerceWebhookController(ExternalIntercepts intercepts, ObjectMapper json) {
        this.intercepts = intercepts;
        this.reader = json.readerFor(ExternalIntercepts.Input.class)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION);
    }

    @PostMapping(path = EcommerceWebhookSecurity.PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
    ExternalIntercepts.Result register(@RequestAttribute(EcommerceWebhookSecurity.SIGNED_BODY) byte[] body,
            @RequestHeader(name = "Idempotency-Key", required = false) String headerKey) {
        ExternalIntercepts.Input input;
        try {
            input = reader.readValue(body);
        } catch (JacksonException failure) {
            throw InboundBatches.invalid("请检查回调报文。");
        }
        if (input == null) {
            throw InboundBatches.invalid("请检查回调报文。");
        }
        String bodyKey = input.bodyKey();
        if (headerKey != null && bodyKey != null && !headerKey.equals(bodyKey)) {
            throw InboundBatches.invalid("请检查回调报文及操作标识。");
        }
        String key = headerKey == null ? bodyKey : headerKey;
        OperationReceipts.requireOperationKey(key);
        return intercepts.register(input.command(), key);
    }
}
