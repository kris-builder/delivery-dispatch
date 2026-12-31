package org.example.delivery.messaging;

import org.example.delivery.settlement.SettlementLedgerService;
import org.springframework.stereotype.Component;

@Component
class FulfillmentEventConsumer {
    private final SettlementLedgerService ledger;

    FulfillmentEventConsumer(SettlementLedgerService ledger) {
        this.ledger = ledger;
    }

    void accrue(OutboxMessage message) {
        if ("PARCEL_DELIVERED".equals(message.type()) && "fulfillment-events".equals(message.topic())) {
            ledger.accrueDeliveredParcel(message.networkId(), message.parcelId(), message.waybillNo());
        }
    }

    void validate(OutboxMessage message) {
        switch (message.type()) {
            case "PARCEL_INBOUND_RECEIVED", "PARCEL_PICKED_UP", "PARCEL_DELIVERED",
                 "PARCEL_DELIVERY_FAILED", "PARCEL_RETURNED_TO_STATION" -> { }
            default -> throw new IllegalArgumentException("Unknown fulfillment event");
        }
    }
}
