package org.example.delivery.messaging;

import org.example.delivery.settlement.SettlementLedgerService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class FulfillmentEventConsumerTests {
    private final SettlementLedgerService ledger = mock(SettlementLedgerService.class);
    private final FulfillmentEventConsumer consumer = new FulfillmentEventConsumer(ledger);

    @Test
    void delegatesOnlyFulfillmentDeliveryToTheIdempotentLedger() {
        consumer.accrue(message("PARCEL_INBOUND_RECEIVED", "fulfillment-events"));
        consumer.accrue(message("PARCEL_DELIVERED", "retention-checks"));
        verifyNoInteractions(ledger);
        consumer.accrue(message("PARCEL_DELIVERED", "fulfillment-events"));
        verify(ledger).accrueDeliveredParcel(2L, 3L, "000-WAYBILL");
    }

    @Test
    void acceptsCurrentEventTypesAndRejectsUnknownMessagesWithoutProjection() {
        for (String type : new String[]{"PARCEL_INBOUND_RECEIVED", "PARCEL_PICKED_UP",
                "PARCEL_DELIVERED", "PARCEL_DELIVERY_FAILED", "PARCEL_RETURNED_TO_STATION"}) {
            consumer.validate(message(type, "fulfillment-events"));
        }
        assertThrows(IllegalArgumentException.class, () -> consumer.validate(message("UNSUPPORTED", "fulfillment-events")));
        verifyNoInteractions(ledger);
    }

    private OutboxMessage message(String type, String topic) {
        return new OutboxMessage(1L, 2L, 3L, "000-WAYBILL", type, topic, "000-WAYBILL", "{}");
    }
}
