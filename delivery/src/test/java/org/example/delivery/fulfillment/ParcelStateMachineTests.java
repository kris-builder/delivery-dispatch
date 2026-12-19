package org.example.delivery.fulfillment;

import java.util.Map;

import org.example.delivery.fulfillment.ParcelStateMachine.Action;
import org.example.delivery.fulfillment.ParcelStateMachine.Stage;
import org.example.delivery.web.ApiProblems;
import org.junit.jupiter.api.Test;

import static org.example.delivery.fulfillment.ParcelStateMachine.Action.*;
import static org.example.delivery.fulfillment.ParcelStateMachine.Stage.*;
import static org.junit.jupiter.api.Assertions.*;

class ParcelStateMachineTests {
    @Test
    void enforcesTheEntireActionAndStageMatrix() {
        Map<Action, Map<Stage, Stage>> allowed = Map.ofEntries(
                Map.entry(RECEIVE, Map.of(EXPECTED, IN_STATION, STATION_RETURNED, IN_STATION, RETURNED_UPSTREAM, IN_STATION)),
                Map.entry(RECEIVE_EXPECTED, Map.of(EXPECTED, IN_STATION)),
                Map.entry(VOID_RECEIPT, Map.of(IN_STATION, EXPECTED)),
                Map.entry(QUARANTINE, Map.of(EXPECTED, QUARANTINED, STATION_RETURNED, QUARANTINED, RETURNED_UPSTREAM, QUARANTINED)),
                Map.entry(RELEASE_QUARANTINE, Map.of(QUARANTINED, IN_STATION)),
                Map.entry(RETURN_UPSTREAM, Map.of(QUARANTINED, RETURNED_UPSTREAM)),
                Map.entry(CLOSE_DAMAGE, Map.of(QUARANTINED, DAMAGED_CLOSED)),
                Map.entry(PICK_UP, Map.of(IN_STATION, OUT_FOR_DELIVERY)),
                Map.entry(RETURN_LOAD, Map.of(OUT_FOR_DELIVERY, IN_STATION)),
                Map.entry(DELIVER, Map.of(OUT_FOR_DELIVERY, DELIVERED)),
                Map.entry(FAIL_DELIVERY, Map.of(OUT_FOR_DELIVERY, PENDING_STATION_RETURN)),
                Map.entry(RECEIVE_FAILED_RETURN, Map.of(PENDING_STATION_RETURN, STATION_RETURNED)),
                Map.entry(SEND_TO_STATION, Map.of(IN_STATION, IN_TRANSFER)),
                Map.entry(RECEIVE_AT_STATION, Map.of(IN_TRANSFER, AT_PICKUP_STATION)),
                Map.entry(RECEIVE_TRANSFER_RETURN, Map.of(IN_TRANSFER, STATION_RETURNED)),
                Map.entry(STATION_PICKUP, Map.of(AT_PICKUP_STATION, DELIVERED)));
        for (Action action : Action.values()) {
            for (Stage stage : Stage.values()) {
                Stage target = allowed.get(action).get(stage);
                String scenario = stage + " / " + action;
                if (target == null) {
                    assertThrows(ApiProblems.Failure.class,
                            () -> ParcelStateMachine.advance(stage.name(), action), scenario);
                } else {
                    assertEquals(target.name(), ParcelStateMachine.advance(stage.name(), action), scenario);
                }
            }
        }
    }
}
